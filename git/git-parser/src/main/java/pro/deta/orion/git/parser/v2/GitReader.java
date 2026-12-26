package pro.deta.orion.git.parser.v2;

import pro.deta.orion.git.parser.v2.fetch.FetchPack;
import pro.deta.orion.git.parser.v2.fetch.FetchPlan;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.GitIndexApi;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.git.parser.v2.read.GitObjectGraph;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.git.parser.v2.read.ResolvedGitObjectRead;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.Closeable;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** A single operation. A graph borrows this reader until close. */
public final class GitReader implements AutoCloseable {
    final GitStorageAccess storage;
    final GitIndexAccess index;

    public GitReader(GitStorageApi storage, GitIndexApi index) throws IOException {
        this(storage, index.createAccess());
    }

    GitReader(GitStorageAccess storage, GitIndexAccess index) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.index = Objects.requireNonNull(index, "index");
    }

    GitReader(GitStorageApi owner, GitIndexAccess index) throws IOException {
        this.index = index;
        try {
            storage = owner.createAccess();
        } catch (IOException | RuntimeException | Error failure) {
            try {
                index.discard();
            } catch (IOException | RuntimeException | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public <T> Optional<T> read(ObjectId id, GitObjectRead<T> consumer) throws IOException {
        Optional<PackId> pack = index.packId();
        ResolvedGitObjectRead<T> reader = new ResolvedGitObjectRead<>(storage, index, pack, consumer);
        if (pack.isPresent()) {
            Optional<IndexedObject> pending = index.findObject(pack.orElseThrow(), id);
            if (pending.isPresent()) {
                return Optional.of(GitObjectRead.read(storage, pending.orElseThrow(), reader));
            }
        }
        return GitObjectRead.read(storage, index, id, reader);
    }

    public GitObjectGraph graph() {
        return new GitObjectGraph(storage, index);
    }

    public void writePack(PackMetadata pack, BufferedByteOutput output) throws IOException {
        try (PackWriter writer = new PackWriter(output, pack.objectCount())) {
            writer.writeObjects(storage, index.objects(pack.packId()));
            if (!writer.finish().equals(pack.packChecksum())) {
                throw new IOException("Exported pack checksum differs from published metadata");
            }
        }
    }

    public void writePack(FetchPlan plan, BufferedByteOutput output) throws IOException {
        FetchPack pack = FetchPack.prepare(storage, index, plan);
        try (PackWriter writer = new PackWriter(output, pack.objectCount())) {
            pack.writeTo(writer);
            writer.finish();
        }
    }

    public List<PackMetadata> packs(PackChecksum checksum) throws IOException {
        return index.packs(checksum);
    }

    public Set<ObjectId> objectIds(PackMetadata pack) throws IOException {
        Set<ObjectId> ids = new HashSet<>();
        for (IndexedObject object : index.objects(pack.packId())) ids.add(object.objectId());
        return ids;
    }

    @Override
    public void close() throws IOException {
        try (Closeable metadata = index::discard; Closeable bytes = storage::discard) {
            // Release bytes before allowing pack cleanup.
        }
    }
}
