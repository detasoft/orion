package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitTransportScheme;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import io.netty.buffer.ByteBuf;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.internal.storage.pack.DeltaEncoder;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.client.GitClientTransportSession;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.schema.orion.v2.RepositoryName;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.zip.DeflaterOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import pro.deta.orion.test.integration.git.FileTestSupport;

class NativeBootstrapGitPackReplayTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String ZERO = "0".repeat(40);
    private static final String REF = "refs/tags/payload";

    @TempDir
    private Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replaysCompletedPackWithItsBaseRegardlessOfUpstreamHistory(boolean disk) throws Exception {
        for (boolean upstreamHasBase : List.of(true, false)) {
            Path bare = directory.resolve("upstream-" + upstreamHasBase + ".git");
            NativeGitRepository repository =
                    disk
                            ? GitStorage.file(
                                            directory.resolve("cache-" + upstreamHasBase),
                                            testRuntime.events())
                .create(RepositoryName.parse("proxy"))
                                    .valueOrFailure("repository")
                            : NativeGitRepository.createInMemory(
                                    RepositoryName.parse("proxy"), testRuntime.events());
            byte[] base = new byte[8192];
            new Random(37).nextBytes(base);
            byte[] target = base.clone();
            target[4096] ^= 1;
            pro.deta.orion.git.parser.v2.id.ObjectId baseId = repository.writeObject(GitObjectType.BLOB, base);
            pro.deta.orion.git.parser.v2.id.ObjectId targetId = repository.writeObject(GitObjectType.BLOB, target);
            ByteArrayOutputStream delta = new ByteArrayOutputStream();
            DeltaEncoder encoder = new DeltaEncoder(delta, base.length, target.length);
            encoder.copy(0, 4096);
            encoder.insert(new byte[]{target[4096]});
            encoder.copy(4097, target.length - 4097);
            ByteArrayOutputStream compressed = new ByteArrayOutputStream();
            try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressed)) {
                deflater.write(delta.toByteArray());
            }
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(bytes), 1);
                 BufferedByteInputV2 input = new BufferedByteInputV2(
                         new ByteArrayInputStream(compressed.toByteArray()))) {
                writer.writeCompressed(GitObjectType.REF_DELTA, delta.size(),
                        Optional.of(new pro.deta.orion.git.parser.v2.id.ObjectId(baseId.toHex())), input);
                writer.finish();
            }
            byte[] original = bytes.toByteArray();
            Optional<PackChecksum> received = ingest(repository, original);
            ByteArrayOutputStream exported = new ByteArrayOutputStream();
            try (GitReader reader = repository.openReader()) {
                PackMetadata metadata = reader.packs(received.orElseThrow()).getFirst();
                reader.writePack(metadata, new OutputStreamBufferedByteOutput(exported));
                byte[] completed = exported.toByteArray();
                assertThat(reader.objectIds(metadata))
                        .contains(new pro.deta.orion.git.parser.v2.id.ObjectId(baseId.toHex()));

                try (Git upstream = Git.init().setDirectory(bare.toFile()).setBare(true).call()) {
                    if (upstreamHasBase) {
                        try (var inserter = upstream.getRepository().newObjectInserter()) {
                            ObjectId id = inserter.insert(Constants.OBJ_BLOB, base);
                            inserter.flush();
                            var ref = upstream.getRepository().updateRef(REF);
                            ref.setNewObjectId(id);
                            ref.update();
                        }
                    }
                    ByteArrayOutputStream sent = new ByteArrayOutputStream();
                    List<RefUpdate> updates = List.of(RefUpdate.fromWire(
                            REF, upstreamHasBase ? baseId.toHex() : ZERO, targetId.toHex()));

                    assertThat(repository.push(new GitClientRepository(location(bare).remoteUri(),
                            recordingTransport(sent), GitClientOptions.defaults()), received, updates, true).refs())
                    .extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.APPLIED);

                    byte[] forwarded = packFrom(sent.toByteArray());
                    assertThat(forwarded).isEqualTo(completed);
                    assertThat(upstream.getRepository().resolve(REF).name()).isEqualTo(targetId.toHex());
                    assertThat(upstream.getRepository().open(ObjectId.fromString(targetId.toHex())).getBytes())
                            .isEqualTo(target);
                }
            }
        }
    }

    @Test
    void buildsMissingObjectsWhenIncomingPackDoesNotCoverTheRequestedCommit() throws Exception {
        NativeGitRepository repository =
                NativeGitRepository.createInMemory(RepositoryName.parse("proxy"), testRuntime.events());
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("config.txt").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "local"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String commit = repository.refs().get("refs/heads/main");
        var unrelated = FileTestSupport.prepared(repository, "other", "unrelated",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("other.txt").write(new byte[]{2});
            return null;
        });
        Optional<PackChecksum> received = ingest(repository, unrelated.pack());
        Path bare = directory.resolve("missing-objects.git");

        try (Git upstream = Git.init().setDirectory(bare.toFile()).setBare(true).call()) {
            assertThat(repository.push(new GitClientRepository(location(bare).remoteUri(),
                            GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()), GitClientOptions.defaults()), received,
                    List.of(RefUpdate.fromWire("refs/heads/main", ZERO, commit)), true).refs())
                    .extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.APPLIED);
            assertThat(upstream.getRepository().resolve("refs/heads/main").name()).isEqualTo(commit);
        }
    }

    private static Optional<PackChecksum> ingest(NativeGitRepository repository, byte[] bytes) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
            return Optional.of(repository.ingestAndPublish(input).packChecksum());
        }
    }

    private static GitClientTransport recordingTransport(ByteArrayOutputStream sent) {
        return (service, uri, options) -> {
            GitClientTransportSession delegate = GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()).open(service, uri, options);
            return new GitClientTransportSession() {
                @Override
                public BufferedByteInputV2 input() {
                    return delegate.input();
                }

                @Override
                public BufferedByteOutput output() {
                    return new BufferedByteOutput() {
                        @Override
                        public void write(ByteBuf buffer) throws IOException {
                            byte[] bytes = new byte[buffer.readableBytes()];
                            buffer.getBytes(buffer.readerIndex(), bytes);
                            sent.writeBytes(bytes);
                            delegate.output().write(buffer);
                        }

                        @Override
                        public void flush() throws IOException {
                            delegate.output().flush();
                        }
                    };
                }

                @Override
                public void close() throws IOException {
                    delegate.close();
                }
            };
        };
    }

    private static byte[] packFrom(byte[] request) {
        for (int index = 0; index + 4 <= request.length; index++) {
            if (request[index] == 'P' && request[index + 1] == 'A'
                    && request[index + 2] == 'C' && request[index + 3] == 'K') {
                return Arrays.copyOfRange(request, index, request.length);
            }
        }
        throw new AssertionError("No pack was sent");
    }

    private static GitUrl location(Path bare) {
        return new GitUrl(bare.toUri(), "refs/heads/main");
    }

}
