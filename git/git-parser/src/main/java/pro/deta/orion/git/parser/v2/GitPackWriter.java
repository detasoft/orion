package pro.deta.orion.git.parser.v2;

import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.index.GitIndexApi;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.pack.PackIngestor;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.git.parser.v2.storage.shared.PackHandle;
import pro.deta.orion.net.io.BufferedByteInputV2;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * Add individual objects or ingest one wire pack. Reads include pending objects.
 * Publish makes the pack visible independently of refs. Close abandons unfinished writes.
 */
public final class GitPackWriter implements AutoCloseable {
    private final GitHashAlgorithm algorithm;
    private final GitReader reader;
    private PackHandle bytes;
    private PackMetadata received;
    private boolean finished;

    public GitPackWriter(GitStorageApi storage, GitIndexApi index) throws IOException {
        algorithm = index.hashAlgorithm();
        reader = new GitReader(storage, index.createAccess(Optional.of(PackId.create())));
    }

    public <T> Optional<T> read(ObjectId id, GitObjectRead<T> consumer) throws IOException {
        return reader.read(id, consumer);
    }

    public ObjectId idOf(GitObjectType type, byte[] data) throws IOException {
        return new ObjectId(algorithm.objectHash(type, data.length).digest(data));
    }

    public ObjectId add(GitObjectType type, byte[] data) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(data))) {
            return add(type, data.length, input);
        }
    }

    private void requireWritable() throws IOException {
        if (finished) throw new IllegalStateException("Pack writer is finished");
        if (algorithm != GitHashAlgorithm.SHA1) throw new IOException("Pack writing requires SHA-1");
    }

    public PackMetadata ingest(BufferedByteInputV2 input) throws IOException {
        requireWritable();
        if (bytes != null || received != null) throw new IllegalStateException("Pack already started");
        try (PackIngestor ingestor = new PackIngestor(input, reader.storage, reader.index)) {
            received = ingestor.ingest();
            return received;
        } catch (IOException | RuntimeException | Error failure) {
            finished = true;
            throw failure;
        }
    }

    public PackMetadata publish() throws IOException {
        requireWritable();
        finished = true;
        PackId packId = reader.index.packId().orElseThrow();
        PackMetadata pack = received;
        if (pack == null) {
            if (bytes == null) throw new IllegalStateException("Pack has not been started");
            bytes.flush();
            pack = PackWriter.metadata(reader.storage, packId, reader.index.objects(packId));
        }
        if (!reader.storage.exists(packId)) throw new IOException("Cannot publish missing pack: " + packId);
        reader.storage.apply();
        return reader.index.publishIndex(pack);
    }

    @Override
    public void close() throws IOException {
        finished = true;
        reader.close();
    }

    public ObjectId add(GitObjectType type, long size, BufferedByteInputV2 input) throws IOException {
        requireWritable();
        if (received != null) throw new IllegalStateException("Pack already ingested");
        if (size < 0) throw new IllegalArgumentException("Negative object size");
        PackId packId = reader.index.packId().orElseThrow();
        MessageDigest hash = algorithm.objectHash(type, size);
        try {
            if (bytes == null) {
                bytes = reader.storage.newPack(packId);
                bytes.writeHeader();
            }
            long start = bytes.size();
            PackWriter.appendCompressed(bytes, size, input, hash);
            ObjectId id = new ObjectId(hash.digest());
            if (reader.index.findObject(packId, id).isPresent() || !reader.index.locations(id).isEmpty()) {
                bytes.truncate(start);
            } else {
                reader.index.addObject(new IndexedObject(packId, id, type, size, start,
                        bytes.size() - start, Optional.empty()));
            }
            return id;
        } catch (IOException | RuntimeException | Error failure) {
            finished = true;
            throw failure;
        }
    }
}
