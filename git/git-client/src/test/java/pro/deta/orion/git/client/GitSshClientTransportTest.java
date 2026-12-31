package pro.deta.orion.git.client;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.GitHubCredentials;
import pro.deta.orion.transport.client.SshCredentials;
import pro.deta.orion.git.parser.wire.GitWireBootstrap;
import pro.deta.orion.git.parser.wire.exchange.InitialRequestData;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionListener;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.password.PasswordAuthenticator;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.ReceivePack;
import org.eclipse.jgit.transport.UploadPack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitSshClientTransportTest {
    @Test
    void rejectsGitHubTokenBeforeConnecting() {
        try (Credentials credentials = new GitHubCredentials("token".toCharArray())) {
            GitClientTransport transport = GitClientTransport.forScheme(
                    GitTransportScheme.SSH, null, credentials);
            URI uri = URI.create("ssh://git@127.0.0.1:1/repository.git");
            assertThatThrownBy(() -> transport.open(GitClientService.UPLOAD_PACK, uri, GitClientOptions.defaults()))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @Test
    void rejectsUnknownServerHostKeyWithVerificationFailure(
            @TempDir Path temporaryDirectory) throws Exception {
        TestRepository repository = createRepository(temporaryDirectory);
        Set<String> knownHosts = Set.of();
        try (TestSshServer server = TestSshServer.start(
                temporaryDirectory, repository.path())) {
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.SSH, null,
                    SshCredentials.password("password".toCharArray(), knownHosts));
            GitClientResult<GitRemoteAdvertisement> result =
                    new GitClientRepository(server.repositoryUri(), transport, GitClientOptions.defaults())
                            .discover(GitClientService.UPLOAD_PACK);

            assertThat(result).isInstanceOf(GitClientResult.Failed.class);
            assertThat(failure(result).kind()).isEqualTo(
                    GitClientFailure.Kind.VERIFICATION_FAILED);
            assertThat(failure(result).retryable()).isFalse();
            Throwable cause = failure(result).cause().getCause();
            assertThat(cause).isInstanceOf(GitSshClientTransport.HostKeyRejectedException.class);
            GitSshClientTransport.HostKeyRejectedException rejected =
                    (GitSshClientTransport.HostKeyRejectedException) cause;
            assertThat(rejected.host()).isEqualTo("127.0.0.1");
            assertThat(rejected.port()).isEqualTo(server.port());
            assertThat(PublicKeyEntry.toString(rejected.serverKey()))
                    .isEqualTo(PublicKeyEntry.toString(server.keyProvider.loadKeys(null).getFirst().getPublic()));
            assertThat(knownHosts).isEmpty();

            knownHosts = Set.of(server.knownHostEntry());
            transport = GitClientTransport.forScheme(GitTransportScheme.SSH, null,
                    SshCredentials.password("password".toCharArray(), knownHosts));
            assertThat(new GitClientRepository(server.repositoryUri(), transport, GitClientOptions.defaults())
                    .discover(GitClientService.UPLOAD_PACK))
                    .isInstanceOf(GitClientResult.Success.class);
        }
    }

    @Test
    void rejectsChangedServerHostKeyWithVerificationFailure(
            @TempDir Path temporaryDirectory) throws Exception {
        TestRepository repository = createRepository(temporaryDirectory);
        Set<String> knownHosts;
        int port;
        try (TestSshServer original = TestSshServer.start(
                temporaryDirectory.resolve("original-key"), repository.path(), 0)) {
            port = original.port();
            knownHosts = Set.of(original.knownHostEntry());
        }
        try (TestSshServer changed = TestSshServer.start(
                temporaryDirectory.resolve("changed-key"), repository.path(), port)) {
            Set<String> previous = knownHosts;
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.SSH, null,
                    SshCredentials.password("password".toCharArray(), knownHosts));
            GitClientResult<GitRemoteAdvertisement> result =
                    new GitClientRepository(changed.repositoryUri(), transport, GitClientOptions.defaults())
                            .discover(GitClientService.UPLOAD_PACK);

            assertThat(result).isInstanceOf(GitClientResult.Failed.class);
            assertThat(failure(result).kind()).isEqualTo(
                    GitClientFailure.Kind.VERIFICATION_FAILED);
            assertThat(failure(result).retryable()).isFalse();
            Throwable cause = failure(result).cause().getCause();
            assertThat(cause).isInstanceOf(GitSshClientTransport.HostKeyRejectedException.class);
            GitSshClientTransport.HostKeyRejectedException rejected =
                    (GitSshClientTransport.HostKeyRejectedException) cause;
            assertThat(rejected.host()).isEqualTo("127.0.0.1");
            assertThat(rejected.port()).isEqualTo(changed.port());
            assertThat(PublicKeyEntry.toString(rejected.serverKey()))
                    .isEqualTo(PublicKeyEntry.toString(changed.keyProvider.loadKeys(null).getFirst().getPublic()));
            assertThat(knownHosts).isEqualTo(previous);

            knownHosts = Set.of(changed.knownHostEntry());
            transport = GitClientTransport.forScheme(GitTransportScheme.SSH, null,
                    SshCredentials.password("password".toCharArray(), knownHosts));
            assertThat(new GitClientRepository(changed.repositoryUri(), transport, GitClientOptions.defaults())
                    .discover(GitClientService.UPLOAD_PACK))
                    .isInstanceOf(GitClientResult.Success.class);
        }
    }

    @Test
    void trustsEitherClusterKeyAtTheSameUrlButRejectsAThird(@TempDir Path directory) throws Exception {
        TestRepository repository = createRepository(directory);
        Path first = directory.resolve("node-one");
        Path second = directory.resolve("node-two");
        Path third = directory.resolve("node-three");
        int port;
        String firstKey;
        String secondKey;
        try (TestSshServer server = TestSshServer.start(first, repository.path(), 0)) {
            port = server.port();
            firstKey = server.knownHostEntry();
        }
        try (TestSshServer server = TestSshServer.start(second, repository.path(), port)) {
            secondKey = server.knownHostEntry();
        }
        java.util.HashSet<String> configured = new java.util.HashSet<>(Set.of(firstKey, secondKey));
        try (Credentials credentials = SshCredentials.password("password".toCharArray(), configured)) {
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.SSH, null, credentials);
            configured.clear();
            for (Path node : List.of(first, second, third)) {
                try (TestSshServer server = TestSshServer.start(node, repository.path(), port)) {
                    GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                            server.repositoryUri(), transport, GitClientOptions.defaults())
                            .discover(GitClientService.UPLOAD_PACK);
                    if (node.equals(third)) {
                        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.VERIFICATION_FAILED);
                    } else {
                        assertThat(result).isInstanceOf(GitClientResult.Success.class);
                    }
                }
            }
        }
    }

    @Test
    void authenticatesWithPrivateKeyThroughCommonTransport(@TempDir Path directory) throws Exception {
        TestRepository repository = createRepository(directory);
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var key = generator.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(key.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        try (TestSshServer server = TestSshServer.start(directory, repository.path());
             Credentials credentials = SshCredentials.privateKey(
                     pem.toCharArray(), Set.of(server.knownHostEntry()))) {
            server.server.setPasswordAuthenticator((user, password, session) -> false);
            server.server.setPublickeyAuthenticator((user, supplied, session) ->
                    "git".equals(user) && key.getPublic().equals(supplied));
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.SSH, null, credentials);

            assertThat(new GitClientRepository(server.repositoryUri(), transport, GitClientOptions.defaults())
                    .discover(GitClientService.UPLOAD_PACK))
                    .isInstanceOf(GitClientResult.Success.class);
        }
    }

    @Test
    void mapsAuthenticationTimeoutToTimeout(@TempDir Path temporaryDirectory)
            throws Exception {
        TestRepository repository = createRepository(temporaryDirectory);
        PasswordAuthenticator stalledAuthentication = (user, password, session) -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            return false;
        };
        try (TestSshServer server = TestSshServer.start(
                temporaryDirectory, repository.path(), stalledAuthentication);
             SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier((session, address, key) -> true);
            client.start();
            GitSshClientTransport transport = new GitSshClientTransport(
                    client, SshCredentials.password("password".toCharArray(), Set.of()));
            Duration timeout = Duration.ofMillis(50);
            GitClientOptions options = new GitClientOptions(
                    timeout, timeout, timeout, Duration.ofSeconds(1), 1);

            GitClientResult<GitRemoteAdvertisement> result =
                    new GitClientRepository(server.repositoryUri(), transport, options)
                            .discover(GitClientService.UPLOAD_PACK);

            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.TIMEOUT);
        }
    }

    @Test
    void closesOnlyTheSessionWhenPasswordLookupFails(@TempDir Path directory) throws Exception {
        TestRepository repository = createRepository(directory);
        AtomicReference<Session> opened = new AtomicReference<>();
        try (TestSshServer server = TestSshServer.start(directory, repository.path());
             SshClient client = SshClient.setUpDefaultClient();
             Credentials unavailable = SshCredentials.password(() -> {
                 throw new IOException("Password unavailable");
             }, Set.of());
             Credentials valid = SshCredentials.password("password".toCharArray(), Set.of())) {
            client.addSessionListener(new SessionListener() {
                @Override
                public void sessionCreated(Session session) {
                    opened.set(session);
                }
            });
            client.setServerKeyVerifier((session, address, key) -> true);
            client.start();
            GitClientOptions options = GitClientOptions.defaults();
            URI uri = server.repositoryUri();
            GitClientRepository first = new GitClientRepository(
                    uri, new GitSshClientTransport(client, unavailable), options);

            assertThat(failure(first.discover(GitClientService.UPLOAD_PACK)).kind())
                    .isEqualTo(GitClientFailure.Kind.AUTHENTICATION_FAILED);
            assertThat(opened.get().isClosed()).isTrue();

            GitClientRepository retry = new GitClientRepository(
                    uri, new GitSshClientTransport(client, valid), options);
            assertThat(retry.discover(GitClientService.UPLOAD_PACK)).isInstanceOf(GitClientResult.Success.class);
        }
    }

    @Test
    void mapsRejectedPasswordToAuthenticationFailure(@TempDir Path temporaryDirectory) throws Exception {
        TestRepository repository = createRepository(temporaryDirectory);
        try (TestSshServer server = TestSshServer.start(temporaryDirectory, repository.path());
             SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier((session, address, key) -> true);
            client.start();
            GitSshClientTransport transport = new GitSshClientTransport(
                    client, SshCredentials.password("wrong".toCharArray(), Set.of()));

            GitClientFailure failure = failure(new GitClientRepository(server.repositoryUri(), transport, GitClientOptions.defaults())
                    .discover(GitClientService.UPLOAD_PACK));

            assertThat(failure.kind()).isEqualTo(GitClientFailure.Kind.AUTHENTICATION_FAILED);
            assertThat(failure.retryable()).isFalse();
        }
    }

    @Test
    void fetchesAndPushesAgainstSshGitServer(@TempDir Path temporaryDirectory)
            throws Exception {
        TestRepository repository = createRepository(temporaryDirectory);
        try (TestSshServer server = TestSshServer.start(
                temporaryDirectory, repository.path());
             SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier((session, address, key) -> true);
            client.start();
            GitSshClientTransport transport = new GitSshClientTransport(
                    client, SshCredentials.password("password".toCharArray(), Set.of()));

            GitClientResult<GitUploadPackResult<Long>> fetch =
                    new GitClientRepository(server.repositoryUri(), transport, GitClientOptions.defaults())
                            .fetch(
                            GitUploadPackRequest.of(
                                    repository.commitId(),
                                    input -> {
                                        assertThat(input.readInt()).isEqualTo(0x5041434b);
                                        return input.newInputStream().transferTo(java.io.OutputStream.nullOutputStream());
                                    }));

            assertThat(fetch).isInstanceOf(GitClientResult.Success.class);

            GitReceivePackRequest delete = new GitReceivePackRequest(
                    List.of(new GitReceivePackRequest.Command(
                            repository.commitId(),
                            GitClientValidation.NULL_ID,
                            "refs/heads/delete-me")),
                    output -> { });
            GitClientResult<GitReceivePackResult> push =
                    new GitClientRepository(server.repositoryUri(), transport, GitClientOptions.defaults())
                            .push(
                            delete);

            assertThat(push).isInstanceOf(GitClientResult.Success.class);
            assertThat(success(push).accepted()).isTrue();
        }

        try (Repository checked = new FileRepositoryBuilder()
                .setGitDir(repository.path().toFile())
                .build()) {
            assertThat(checked.exactRef("refs/heads/delete-me")).isNull();
        }
    }

    @Test
    void rejectsPasswordEmbeddedInUri() throws Exception {
        try (SshClient client = SshClient.setUpDefaultClient()) {
            GitSshClientTransport transport = new GitSshClientTransport(
                    client, Credentials.none());

            assertThatThrownBy(() -> transport.open(
                    GitClientService.UPLOAD_PACK,
                    URI.create("ssh://user:secret@example.invalid/repository.git"),
                    GitClientOptions.defaults()))
                    .isInstanceOf(GitClientTransportException.class)
                    .hasMessageNotContaining("secret");
        }
    }

    @Test
    void rejectsUrisWithoutUserBeforeConnecting() throws Exception {
        try (SshClient client = SshClient.setUpDefaultClient()) {
            GitSshClientTransport transport = new GitSshClientTransport(
                    client, Credentials.none());

            assertThatThrownBy(() -> transport.open(
                    GitClientService.UPLOAD_PACK,
                    URI.create("ssh://example.invalid/repository.git"),
                    GitClientOptions.defaults()))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T success(GitClientResult<T> result) {
        return ((GitClientResult.Success<T>) result).value();
    }

    @SuppressWarnings("unchecked")
    private static <T> GitClientFailure failure(GitClientResult<T> result) {
        return ((GitClientResult.Failed<T>) result).failure();
    }

    private static TestRepository createRepository(Path temporaryDirectory)
            throws Exception {
        Path seedDirectory = temporaryDirectory.resolve("seed");
        ObjectId commitId;
        try (Git seed = Git.init()
                .setDirectory(seedDirectory.toFile())
                .setInitialBranch("main")
                .call()) {
            Files.writeString(seedDirectory.resolve("README.md"), "SSH fixture\n");
            seed.add().addFilepattern("README.md").call();
            commitId = seed.commit()
                    .setMessage("Seed repository")
                    .setAuthor("Orion Test", "orion@example.invalid")
                    .setCommitter("Orion Test", "orion@example.invalid")
                    .call();
        }
        Path bareRepository = temporaryDirectory.resolve("repository.git");
        try (Git remote = Git.cloneRepository()
                .setURI(seedDirectory.toUri().toString())
                .setDirectory(bareRepository.toFile())
                .setBare(true)
                .call()) {
            RefUpdate branch = remote.getRepository()
                    .updateRef("refs/heads/delete-me");
            branch.setNewObjectId(commitId);
            assertThat(branch.update()).isEqualTo(RefUpdate.Result.NEW);
        }
        return new TestRepository(bareRepository, commitId.name());
    }

    private record TestRepository(Path path, String commitId) {
    }

    private static final class TestSshServer implements AutoCloseable {
        private final SshServer server;
        private final SimpleGeneratorHostKeyProvider keyProvider;

        private TestSshServer(
                SshServer server,
                SimpleGeneratorHostKeyProvider keyProvider) {
            this.server = server;
            this.keyProvider = keyProvider;
        }

        private static TestSshServer start(
                Path temporaryDirectory,
                Path repositoryPath) throws Exception {
            return start(temporaryDirectory, repositoryPath,
                    (user, password, session) ->
                            "git".equals(user) && "password".equals(password));
        }

        private static TestSshServer start(
                Path temporaryDirectory,
                Path repositoryPath,
                PasswordAuthenticator passwordAuthenticator) throws Exception {
            return start(temporaryDirectory.resolve("host-key"), repositoryPath, 0,
                    passwordAuthenticator);
        }

        private static TestSshServer start(
                Path hostKey,
                Path repositoryPath,
                int port) throws Exception {
            return start(hostKey, repositoryPath, port,
                    (user, password, session) ->
                            "git".equals(user) && "password".equals(password));
        }

        private static TestSshServer start(
                Path hostKey,
                Path repositoryPath,
                int port,
                PasswordAuthenticator passwordAuthenticator) throws Exception {
            SshServer server = SshServer.setUpDefaultServer();
            server.setHost("127.0.0.1");
            server.setPort(port);
            SimpleGeneratorHostKeyProvider keyProvider =
                    new SimpleGeneratorHostKeyProvider(hostKey);
            server.setKeyPairProvider(keyProvider);
            server.setPasswordAuthenticator(passwordAuthenticator);
            server.setCommandFactory((channel, command) ->
                    new GitCommand(repositoryPath, command));
            server.start();
            return new TestSshServer(server, keyProvider);
        }

        private String knownHostEntry() {
            return PublicKeyEntry.toString(keyProvider.loadKeys(null).getFirst().getPublic());
        }

        private int port() {
            return server.getPort();
        }

        private URI repositoryUri() {
            return URI.create("ssh://git@127.0.0.1:"
                    + server.getPort() + "/team/demo.git");
        }

        @Override
        public void close() throws Exception {
            server.stop(true);
        }
    }

    private static final class GitCommand implements Command {
        private final Path repositoryPath;
        private final String command;
        private InputStream input;
        private OutputStream output;
        private OutputStream error;
        private ExitCallback exit;
        private Thread worker;

        private GitCommand(Path repositoryPath, String command) {
            this.repositoryPath = repositoryPath;
            this.command = command;
        }

        @Override
        public void setInputStream(InputStream input) {
            this.input = input;
        }

        @Override
        public void setOutputStream(OutputStream output) {
            this.output = output;
        }

        @Override
        public void setErrorStream(OutputStream error) {
            this.error = error;
        }

        @Override
        public void setExitCallback(ExitCallback exit) {
            this.exit = exit;
        }

        @Override
        public void start(ChannelSession channel, Environment environment) {
            worker = Thread.ofVirtual().start(this::run);
        }

        private void run() {
            try (Repository repository = new FileRepositoryBuilder()
                    .setGitDir(repositoryPath.toFile())
                    .build()) {
                InitialRequestData request = GitWireBootstrap.sshCommandData(command, null);
                if (!"team/demo".equals(request.repositoryPath())) {
                    throw new IllegalArgumentException("Unexpected repository path");
                }
                switch (request.service()) {
                    case UPLOAD_PACK -> new UploadPack(repository).upload(input, output, error);
                    case RECEIVE_PACK -> {
                        ReceivePack receivePack = new ReceivePack(repository);
                        receivePack.setAllowDeletes(true);
                        receivePack.receive(input, output, error);
                    }
                }
                exit.onExit(0);
            } catch (Exception exception) {
                exit.onExit(1, "Git command failed");
            }
        }

        @Override
        public void destroy(ChannelSession channel) {
            if (worker != null) {
                worker.interrupt();
            }
        }
    }
}
