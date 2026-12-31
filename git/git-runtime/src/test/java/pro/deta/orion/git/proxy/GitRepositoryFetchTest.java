package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitTransportScheme;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectInserter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.client.GitClientTransportSession;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.git.parser.v2.pkt.GitPktLine;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import pro.deta.orion.test.integration.git.FileTestSupport;

class GitRepositoryFetchTest {
    static void fetch(GitUrl location, GitClientTransport transport, NativeGitRepository repository) {
        ProxyNativeGitRepository.fetch(location,
                new GitClientRepository(location.remoteUri(), transport, GitClientOptions.defaults()), repository);
    }

    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    private Path tempDir;

    @Test
    void fetchesAndRefreshesSelectedRefIntoNativeRepository() throws Exception {
        Upstream upstream = upstream("first");
        GitUrl location = location(upstream.bare());
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse(GitRepositoryFactory.proxyName(location)))
                .valueOrFailure("create proxy");

        try {
            fetch(location, GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()), repository);
            assertThat(
                            repository.ref(location.refName()).<byte[], Exception>read(
                                            file -> file.entry("orion.xml").readBytes()))
                    .isEqualTo("first".getBytes());

            Files.writeString(upstream.worktree().resolve("orion.xml"), "second");
            upstream.git().add().addFilepattern("orion.xml").call();
            upstream.git().commit().setMessage("second").setAuthor("Test", "test@example.invalid").call();
            upstream.git().push().setRemote(upstream.bare().toUri().toString()).call();

            fetch(location, GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()), repository);
            assertThat(
                            repository.ref(location.refName()).<byte[], Exception>read(
                                            file -> file.entry("orion.xml").readBytes()))
                    .isEqualTo("second".getBytes());
        } finally {
            upstream.git().close();
        }
    }

    @Test
    void missingUpstreamFailsWithoutDisclosingItsPath() {
        Path missing = tempDir.resolve("credential-looking-upstream.git");
        GitUrl location = location(missing);
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse(GitRepositoryFactory.proxyName(location)))
                .valueOrFailure("create proxy");

        assertThatThrownBy(() -> {
            fetch(
                    location,
                    GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()),
                    repository);
        }).isInstanceOf(BootstrapGitProxyException.class)
                .hasMessage("Remote Git bootstrap failed during upstream discovery")
                .hasMessageNotContaining("credential-looking")
                .hasMessageNotContaining("sensitive-token");
    }

    @Test
    void rewindsSelectedRefToObjectAlreadyPresentWithoutPackData() throws Exception {
        Upstream upstream = upstream("first");
        GitUrl location = location(upstream.bare());
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse(GitRepositoryFactory.proxyName(location)))
                .valueOrFailure("create proxy");
        String firstId = upstream.git().getRepository().resolve("refs/heads/main").name();
        try {
            Files.writeString(upstream.worktree().resolve("orion.xml"), "second");
            upstream.git().add().addFilepattern("orion.xml").call();
            upstream.git().commit().setMessage("second")
                    .setAuthor("Test", "test@example.invalid").call();
            upstream.git().push().setRemote(upstream.bare().toUri().toString()).call();
            fetch(location, GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()), repository);

            upstream.git().reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD)
                    .setRef(firstId).call();
            upstream.git().push().setRemote(upstream.bare().toUri().toString())
                    .setForce(true).call();
            AtomicInteger connections = new AtomicInteger();
            GitClientTransport discoveryOnly = (service, uri, options) -> {
                assertThat(connections.incrementAndGet()).as("only discover; no pack download").isEqualTo(1);
                return GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()).open(service, uri, options);
            };
            fetch(location, discoveryOnly, repository);

            assertThat(repository.refs()).containsEntry(location.refName(), firstId);
            assertThat(
                            repository.ref(location.refName()).<byte[], Exception>read(
                                            file -> file.entry("orion.xml").readBytes()))
                    .isEqualTo("first".getBytes());
        } finally {
            upstream.git().close();
        }
    }

    @ParameterizedTest
    @CsvSource({"100664, true", "100664, false", "300644, true", "150000, true"})
    void validatesTreeModesInParentBeforePublishingFetchedTip(String mode, boolean includeBlob) throws Exception {
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse("proxy")).valueOrFailure("create proxy");
        testRuntime.own(repository);
        byte[] content = {42};
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ObjectId blob;
        ObjectId tree;
        ObjectId tip;
        byte[] raw;
        try (ObjectInserter.Formatter formatter = new ObjectInserter.Formatter();
             PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(bytes), includeBlob ? 5 : 4)) {
            blob = new ObjectId(formatter.idFor(Constants.OBJ_BLOB, content).name());
            if (includeBlob) write(writer, GitObjectType.BLOB, content);
            ByteArrayOutputStream entry = new ByteArrayOutputStream();
            entry.writeBytes((mode + " unique\0").getBytes(StandardCharsets.US_ASCII));
            entry.writeBytes(blob.toBytes());
            raw = entry.toByteArray();
            tree = new ObjectId(formatter.idFor(Constants.OBJ_TREE, raw).name());
            write(writer, GitObjectType.TREE, raw);
            byte[] parent = ("tree " + tree + "\n\nA\n").getBytes(StandardCharsets.US_ASCII);
            write(writer, GitObjectType.COMMIT, parent);
            byte[] empty = new byte[0];
            write(writer, GitObjectType.TREE, empty);
            byte[] head = ("tree " + formatter.idFor(Constants.OBJ_TREE, empty).name()
                    + "\nparent " + formatter.idFor(Constants.OBJ_COMMIT, parent).name() + "\n\nB\n")
                    .getBytes(StandardCharsets.US_ASCII);
            tip = new ObjectId(formatter.idFor(Constants.OBJ_COMMIT, head).name());
            write(writer, GitObjectType.COMMIT, head);
            writer.finish();
        }
        GitClientTransport transport = packTransport(tip, bytes.toByteArray());
        GitUrl location = location(tempDir.resolve("upstream.git"));
        if (includeBlob && mode.equals("100664")) {
            fetch(location, transport, repository);
            assertThat(repository.refs()).containsEntry(location.refName(), tip.toHex());
            assertThat(repository.readObject(blob).orElseThrow().data()).isEqualTo(content);
        } else {
            assertThatThrownBy(() -> fetch(location, transport, repository))
                    .isInstanceOf(BootstrapGitProxyException.class)
                    .hasMessage("Remote Git bootstrap failed during complete object validation");
            assertThat(repository.refs()).isEmpty();
            if (includeBlob) {
                assertThatThrownBy(() -> repository.hasCompleteObjectClosure(tip))
                        .isInstanceOf(UncheckedIOException.class)
                        .cause().isInstanceOf(IOException.class).hasMessageContaining(tree.toHex());
            } else {
                assertThat(repository.readObject(blob)).isEmpty();
                assertThat(repository.hasCompleteObjectClosure(tip)).isFalse();
            }
        }
        assertThat(repository.readObject(tip)).isPresent();
        assertThat(repository.readObject(tree).orElseThrow().data()).isEqualTo(raw);
    }

    private static void write(PackWriter writer, GitObjectType type, byte[] bytes) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
            writer.writeObject(type, bytes.length, input);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"ffffffffffffffffffffffffffffffffffffffff", "invalid-private-tree"})
    void rejectsInvalidDownloadedObjectGraphBeforeRefPublication(String tree) throws Exception {
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse("proxy")).valueOrFailure("create proxy");
        byte[] content = ("tree " + tree + "\n\ninvalid tree\n").getBytes(StandardCharsets.UTF_8);
        ObjectId commit;
        try (ObjectInserter.Formatter formatter = new ObjectInserter.Formatter()) {
            commit = new ObjectId(formatter.idFor(Constants.OBJ_COMMIT, content).name());
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(bytes), 1);
             BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(content))) {
            writer.writeObject(GitObjectType.COMMIT, content.length, input);
            writer.finish();
        }
        GitClientTransport transport = packTransport(commit, bytes.toByteArray());

        assertThatThrownBy(() -> fetch(
                location(tempDir.resolve("upstream.git")), transport, repository))
                .isInstanceOf(BootstrapGitProxyException.class)
                .hasMessage("Remote Git bootstrap failed during complete object validation");
        assertThat(repository.readObject(commit)).isPresent();
        assertThat(repository.refs()).isEmpty();
    }

    @Test
    void failedDownloadsDoNotPublishObjectsOrRefs() throws Exception {
        FileTestSupport.Prepared prepared;
        try (NativeGitRepository source = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse("source")).valueOrFailure("source")) {
            prepared = FileTestSupport.prepared(source, "main", "initial", VcChangeAuthor.EMPTY,
                    fileAccess -> {
                fileAccess.entry("orion.xml").write(new byte[]{1, 2, 3});
                return null;
            });
        }
        byte[] valid = prepared.pack();
        byte[] corrupt = valid.clone();
        corrupt[corrupt.length - 1] ^= 1;
        ObjectId commit = prepared.refUpdates().getFirst().newId().orElseThrow();
        for (GitClientTransport transport : List.of(
                packTransport(commit, Arrays.copyOf(valid, valid.length - 1)),
                packTransport(commit, corrupt),
                packTransport(commit, Arrays.copyOf(valid, valid.length + 1)),
                packTransport(commit, valid, true))) {
            try (NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse("proxy")).valueOrFailure("proxy")) {
                assertThatThrownBy(() -> fetch(
                        location(tempDir.resolve("upstream.git")), transport, repository))
                        .isInstanceOf(BootstrapGitProxyException.class);
                assertThat(repository.refs()).isEmpty();
                repository.index().withAccess(access -> {
                    assertThat(access.packs()).isEmpty();
                    assertThat(access.locations(commit)).isEmpty();
                    return null;
                });
            }
        }
    }

    @Test
    void reportsConcurrentLocalRefPublicationAsAConflictWithoutChangingRefs() throws Exception {
        Upstream upstream = upstream("remote");
        GitUrl location = location(upstream.bare());
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse("proxy")).valueOrFailure("create proxy");
        FileTestSupport.initialize(repository, "refs/heads/main");
        try (GitFileAccess fileAccess =
                repository.ref("refs/heads/main").open()) {
            fileAccess.entry("orion.xml").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "local"));
            repository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
        }

        FileTestSupport.initialize(repository, "refs/heads/incoming");
        try (GitFileAccess fileAccess =
                repository.ref("refs/heads/incoming").open()) {
            fileAccess.entry("orion.xml").write(new byte[] {2});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "remote"));
            repository.ref("refs/heads/incoming").update(fileAccess.baseRevision(), commit);
        }

        Map<String, String> before = repository.refs();
        String concurrent = before.get("refs/heads/incoming");
        AtomicInteger connections = new AtomicInteger();
        GitClientTransport transport = (service, uri, options) -> {
            if (connections.incrementAndGet() == 1) {
                repository.updateRefs(List.of(RefUpdate.fromWire(
                        location.refName(), before.get(location.refName()), concurrent)), true);
            }
            return GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none()).open(service, uri, options);
        };

        try {
            assertThatThrownBy(() -> fetch(location, transport, repository))
                    .isInstanceOfSatisfying(BootstrapGitProxyException.class, failure -> {
                        assertThat(failure.status()).isEqualTo(GitProxyConfiguration.SyncStatus.CONFLICT);
                        assertThat(failure.getCause()).isInstanceOfSatisfying(GitRefConflictException.class,
                                conflict -> assertThat(conflict.actual()).contains(new ObjectId(concurrent)));
                    });
            assertThat(repository.refs()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "refs/heads/main", concurrent, "refs/heads/incoming", concurrent));
        } finally {
            upstream.git().close();
        }
    }

    private static GitClientTransport packTransport(ObjectId commit, byte[] pack) throws IOException {
        return packTransport(commit, pack, false);
    }

    private static GitClientTransport packTransport(ObjectId commit, byte[] pack, boolean failClose)
            throws IOException {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        BufferedByteOutput output = new OutputStreamBufferedByteOutput(response);
        new GitPktLine.Data((commit.toHex() + " refs/heads/main\n")
                .getBytes(StandardCharsets.US_ASCII)).writeTo(output);
        GitPktLine.Control.FLUSH.writeTo(output);
        new GitPktLine.Data("NAK\n".getBytes(StandardCharsets.US_ASCII)).writeTo(output);
        output.write(pack);
        byte[] bytes = response.toByteArray();
        return (service, uri, options) -> new GitClientTransportSession() {
            private final BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes) {
                @Override
                public synchronized int read(byte[] target, int offset, int length) {
                    return super.read(target, offset, Math.min(length, 3));
                }
            });
            private final BufferedByteOutput sink = new OutputStreamBufferedByteOutput(OutputStream.nullOutputStream());

            @Override
            public BufferedByteInputV2 input() {
                return input;
            }

            @Override
            public BufferedByteOutput output() {
                return sink;
            }

            @Override
            public void close() throws IOException {
                input.close();
                if (failClose) throw new IOException("Failed to close after successful download");
            }
        };
    }

    private Upstream upstream(String content) throws Exception {
        Path worktree = tempDir.resolve("worktree");
        Path bare = tempDir.resolve("upstream.git");
        Git git = Git.init().setDirectory(worktree.toFile()).setInitialBranch("main").call();
        Files.writeString(worktree.resolve("orion.xml"), content);
        git.add().addFilepattern("orion.xml").call();
        git.commit().setMessage("first").setAuthor("Test", "test@example.invalid").call();
        try (Git ignored = Git.cloneRepository()
                .setURI(worktree.toUri().toString())
                .setDirectory(bare.toFile())
                .setBare(true)
                .call()) {
            // Bare fixture is ready.
        }
        return new Upstream(git, worktree, bare);
    }

    private static GitUrl location(Path upstream) {
        return new GitUrl(upstream.toUri(), "refs/heads/main");
    }

    private record Upstream(Git git, Path worktree, Path bare) {
    }
}
