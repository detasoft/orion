package pro.deta.orion.test;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;



import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.eclipse.jgit.transport.RefSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.BootstrapContext;
import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.acl.OrionAccessControlServiceImpl;
import pro.deta.orion.auth.AccessControlUserUpdate;
import pro.deta.orion.component.OrionComponent;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.lifecycle.OrionApplicationLifecycle;
import pro.deta.orion.auth.DefaultAccessControl;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.Role;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.transport.http.OrionAccessControlSchemaRoute;
import pro.deta.orion.schema.orion.OrionDocumentCodec;

import pro.deta.orion.config.OrionDocumentRevision;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.ERR;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.FIN;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;

class OrionStartupIT {
    private static final String BRANCH = "master";
    private static final String ACL_FILE = "orion.xml";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void freshStartCreatesInitialStorageAndStopsCleanly() throws IOException {
        Path orionRoot = tempDir.resolve("orion");

        try (StartedOrion orion = startServerWithConfig(serverConfiguration(orionRoot))) {
            assertInitialConfigurationCreated(configurationRepository(orion));
        }

        assertInitialConfigurationCreated(orionRoot);
    }

    @Test
    void automaticallyAssignedPortsServeConcurrentRuntimesAndAllowRestart() throws Exception {
        Path firstRoot = tempDir.resolve("first-orion");
        Path secondRoot = tempDir.resolve("second-orion");
        BootstrapConfiguration firstConfiguration = serverConfiguration(firstRoot);
        BootstrapConfiguration secondConfiguration = serverConfiguration(secondRoot);

        try (StartedOrion second = startServerWithConfig(secondConfiguration)) {
            try (StartedOrion first = startServerWithConfig(firstConfiguration)) {
                assertThat(first.httpUrl("/").getPort()).isPositive();
                assertThat(second.httpUrl("/").getPort()).isPositive();
                assertThat(first.httpUrl("/").getPort()).isNotEqualTo(second.httpUrl("/").getPort());
                assertThat(List.of(first.gitPort(), first.httpPort(), first.sshPort(),
                        second.gitPort(), second.httpPort(), second.sshPort())).doesNotHaveDuplicates();
                assertGitAndSshAcceptConnections(first);
                assertGitAndSshAcceptConnections(second);
                assertThat(validateOrionXml(first, readFileFromAclRepository(configurationRepository(first))))
                        .containsEntry("valid", true);
                assertThat(validateOrionXml(second, readFileFromAclRepository(configurationRepository(second))))
                        .containsEntry("valid", true);
            }
            try (StartedOrion restarted = startServerWithConfig(firstConfiguration)) {
                assertThat(restarted.httpUrl("/").getPort()).isPositive();
                assertThat(restarted.httpUrl("/").getPort()).isNotEqualTo(second.httpUrl("/").getPort());
                assertGitAndSshAcceptConnections(restarted);
                assertThat(validateOrionXml(restarted, readFileFromAclRepository(configurationRepository(restarted))))
                        .containsEntry("valid", true);
                assertThat(validateOrionXml(second, readFileFromAclRepository(configurationRepository(second))))
                        .containsEntry("valid", true);
            }
        }
    }

    @Test
    void restartUsesExistingStorageWithoutRewritingAcl() throws IOException {
        Path orionRoot = tempDir.resolve("orion");

        try (StartedOrion ignored = startServerWithConfig(serverConfiguration(orionRoot))) {
            assertThat(ignored.component().configurationEditor().current().result())
                    .isInstanceOf(pro.deta.orion.util.Result.Success.class);
        }

        assertInitialConfigurationCreated(orionRoot);
        String initialAclCommit = aclHead(orionRoot);

        try (StartedOrion restarted = startServerWithConfig(serverConfiguration(orionRoot))) {
            assertThat(restarted.component().configurationEditor().current().revision())
                    .isEqualTo(new pro.deta.orion.util.VcRevision.Stored(initialAclCommit));
        }
        assertInitialConfigurationCreated(orionRoot);
        assertThat(aclHead(orionRoot)).isEqualTo(initialAclCommit);
    }

    @Test
    void createdOrionConfigurationMatchesPublishedSchema() throws Exception {
        Path orionRoot = tempDir.resolve("orion");

        try (StartedOrion orion = startServerWithConfig(serverConfiguration(orionRoot))) {
            byte[] aclContent = readFileFromAclRepository(configurationRepository(orion));

            Map<String, Object> validation = validateOrionXml(orion, aclContent);

            assertThat(validation).containsEntry("valid", true);
            assertThat(validation).doesNotContainKey("message");
        }
    }

    @Test
    void remoteGitAclIsLoadedAndSavedThroughRuntime() throws Exception {
        Path orionRoot = tempDir.resolve("orion");
        Path remoteAclRepository = tempDir.resolve("remote-acl.git");
        seedRemoteAclRepository(remoteAclRepository, accessControlWithUsers("root", "remote-user"));
        BootstrapConfiguration configuration = serverConfiguration(orionRoot);
        configuration.getBootstrap().getConfiguration().setLocation("git+" + remoteAclRepository.toUri());
        configuration.getBootstrap().getConfiguration().setPath(ACL_FILE);

        OrionDocument loadedDocument;

        try (StartedOrion orion = startServerWithConfig(configuration)) {
            OrionDocumentRevision configurationFile = orion.component().configurationEditor().current();
            loadedDocument = configurationFile.result().valueOrFailure("Cannot read configuration document");

            assertThat(hasUser(loadedDocument.system().accessControl(), "remote-user")).isTrue();
            assertThat(loadedDocument.system().proxies()).isEmpty();
            assertThat(orion.repositoryProvider().registeredProjects()).isEmpty();

            OrionDocument updatedDocument = loadedDocument.replaceAccessControl(
                    accessControlWithUsers("root", "saved-remote-user"));
            TestRuntimeBootstrap.updateConfiguration(orion.component(), configurationFile.revision(),
                    new pro.deta.orion.internal.ChangeMetadata(UserEmail.EMPTY, "Update remote configuration"),
                    ignored -> updatedDocument);

            assertThat(orion.accessControlService().userExists("remote-user")).isFalse();
            assertThat(orion.accessControlService().userExists("saved-remote-user")).isTrue();
        }

        OrionDocument savedDocument = OrionDocumentCodec.read(
                new ByteArrayInputStream(readFileFromRepository(remoteAclRepository, ACL_FILE)));
        assertThat(hasUser(savedDocument.system().accessControl(), "remote-user")).isFalse();
        assertThat(hasUser(savedDocument.system().accessControl(), "saved-remote-user")).isTrue();
        assertThat(savedDocument.system().proxies()).isEqualTo(loadedDocument.system().proxies());

        try (StartedOrion orion = startServerWithConfig(configuration)) {
            OrionDocument restartedDocument = OrionDocumentCodec.read(new ByteArrayInputStream(
                    TestRuntimeBootstrap.configurationXml(orion.component().configurationEditor())));

            assertThat(orion.accessControlService().userExists("remote-user")).isFalse();
            assertThat(orion.accessControlService().userExists("saved-remote-user")).isTrue();
            assertThat(restartedDocument.system().proxies()).isEqualTo(loadedDocument.system().proxies());
            assertThat(orion.repositoryProvider().registeredProjects()).isEmpty();
        }
    }

    @Test
    void startsWithVersionTwoAclAndPersistsUserUpdates() throws Exception {
        Path orionRoot = tempDir.resolve("orion");
        Path configuredAclRepository = tempDir.resolve("configured-acl.git");
        seedRemoteAclRepository(configuredAclRepository, accessControlWithUsers("root", "configured-user"));
        BootstrapConfiguration configuration = serverConfiguration(orionRoot);
        configuration.getBootstrap().getConfiguration().setLocation(configuredAclRepository.toUri().toString());
        configuration.getBootstrap().getConfiguration().setPath(ACL_FILE);

        try (StartedOrion orion = startServerWithConfig(configuration)) {
            assertThat(orion.accessControlService().userExists("configured-user")).isTrue();
            assertThat(new String(readFileFromRepository(configuredAclRepository, ACL_FILE), StandardCharsets.UTF_8))
                    .contains("<orion schemaVersion=\"2\">")
                    .doesNotContain("<AccessControl");
            AccessControlUserUpdate update = new AccessControlUserUpdate(
                    "new-user", "new@example.test", List.of(), List.of());
            TestRuntimeBootstrap.withAccess(orion.component().configurationEditor(),
                    new pro.deta.orion.internal.ChangeMetadata(
                            new UserEmail(update.id(), update.email()),
                            "createOrUpdateUser() " + update.id()),
                    edit -> {
                        edit.createOrUpdateUser(update);
                        edit.apply();
                        return null;
                    });
        }

        byte[] savedAcl = readFileFromRepository(configuredAclRepository, ACL_FILE);
        assertThat(new String(savedAcl, StandardCharsets.UTF_8))
                .contains("<orion schemaVersion=\"2\">")
                .doesNotContain("<AccessControl");
        AccessControl accessControl = deserialize(savedAcl);
        assertThat(hasUser(accessControl, "configured-user")).isTrue();
        assertThat(hasUser(accessControl, "new-user")).isTrue();
    }

    @Test
    void serverShutdownDoesNotBreakStandaloneJGitPushInSameJvm() throws Exception {
        Path orionRoot = tempDir.resolve("orion");

        try (StartedOrion orion = startServerWithConfig(serverConfiguration(orionRoot))) {
            assertInitialConfigurationCreated(configurationRepository(orion));
        }

        pushToBareRepository(tempDir.resolve("standalone-jgit"));
    }

    @Test
    void httpShutdownRequestStopsServerPromptly() throws Exception {
        Path orionRoot = tempDir.resolve("orion");

        StartedOrion orion = startServerWithConfig(serverConfiguration(orionRoot));
        boolean shutdownCompleted = false;
        try {
            String token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);

            long startedAtNanos = System.nanoTime();
            int responseCode = postShutdown(orion, token);
            orion.lifecycle().waitForShutdown();
            shutdownCompleted = true;
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos);

            assertThat(responseCode).isEqualTo(HttpURLConnection.HTTP_ACCEPTED);
            assertThat(elapsedMillis).isLessThan(2_000);
        } finally {
            if (!shutdownCompleted) {
                orion.close();
            }
        }
    }

    @Test
    void occupiedHttpPortFailsRootStartupAndStillShutsDownCleanly() throws Exception {
        Path orionRoot = tempDir.resolve("orion-port-conflict");
        BootstrapConfiguration configuration = serverConfiguration(orionRoot);
        configuration.getTransport().getGit().setEnabled(false);
        configuration.getTransport().getSsh().setEnabled(false);

        ServerSocket occupiedHttpPort = bindHttpPort(configuration);
        configuration.getTransport().getHttp().setPort(occupiedHttpPort.getLocalPort());
        try {
            OrionComponent orionComponent = TestRuntimeBootstrap
                    .componentBuilder(
                            configuration,
                            new OrionKeyMaterial(),
                            session -> {
                        throw new IllegalStateException("SSH host key material is not available");
                    })
                    .build();
            OrionApplicationLifecycle lifecycle = orionComponent.orionApplicationLifecycle();

            assertThat(lifecycle.runApplication()).isEqualTo(ERR);
            assertThat(lifecycle.describeLifecycle())
                    .contains("orion: ERR", "transports: ERR", "http: ERR")
                    .doesNotContain("http: RUNNING");

            assertThat(lifecycle.shutdownApplication()).isEqualTo(FIN);
            lifecycle.waitForShutdown();

            occupiedHttpPort.close();
            assertCanBindHttpPort(configuration);
        } finally {
            occupiedHttpPort.close();
        }
    }

    @Test
    void unavailableRemoteAclStorageFailsBeforeRuntimeConstruction() throws Exception {
        Path orionRoot = tempDir.resolve("orion-acl-failure");
        Path missingRemoteAclRepository = tempDir.resolve("missing-acl.git");
        BootstrapConfiguration configuration = serverConfiguration(orionRoot);
        configuration.getBootstrap().getConfiguration()
                .setLocation("git+" + missingRemoteAclRepository.toUri());
        configuration.getBootstrap().getConfiguration().setPath(ACL_FILE);
        configuration.getTransport().getGit().setEnabled(false);
        configuration.getTransport().getSsh().setEnabled(false);

        try (ServerSocket occupiedHttpPort = bindHttpPort(configuration)) {
            configuration.getTransport().getHttp().setPort(occupiedHttpPort.getLocalPort());
            assertThatThrownBy(
                            () ->
                                    BootstrapContext.open(
                                            configuration,
                                            Map.of(),
                                            false, new pro.deta.orion.event.OrionEventManager()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Bootstrap inputs are unavailable or invalid");
        }
        assertCanBindHttpPort(configuration);
    }

    private static StartedOrion startServerWithConfig(BootstrapConfiguration orionConfiguration) {
        try {
            TestServerIdentityMaterial identity = TestServerIdentityMaterial.open(orionConfiguration);
            OrionComponent orionComponent = TestRuntimeBootstrap
                    .componentBuilder(orionConfiguration, identity.material(), identity.sshHostKeys())
                    .build();
            OrionApplicationLifecycle lifecycle = orionComponent.orionApplicationLifecycle();
            assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
            lifecycle.waitForStarting();
            return new StartedOrion(
                    orionComponent,
                    orionConfiguration,
                    lifecycle,
                    orionComponent.orionAccessControlService(),
                    orionComponent.nativeGitRepositoryProvider(),
                    identity,
                    orionComponent.nativeGitTransport().boundPort(),
                    orionComponent.httpTransport().boundHttpPort(),
                    orionComponent.sshTransport().boundPort());
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot start Orion test runtime", failure);
        }
    }

    private static void assertInitialConfigurationCreated(Path orionRoot) throws IOException {
        try (GitStorage storage = repositoryStorage(orionRoot);
             NativeGitRepository repository = storage.open(RepositoryName.parse("orion")).valueOrFailure("orion")) {
            assertInitialConfigurationCreated(repository);
        }
    }

    private static void assertInitialConfigurationCreated(NativeGitRepository repository) throws IOException {
        byte[] content = readFileFromAclRepository(repository);
        AccessControl accessControl = OrionDocumentCodec.read(new ByteArrayInputStream(content)).system().accessControl();
        assertThat(hasUser(accessControl, "root")).isTrue();
        assertThat(hasRole(accessControl, "ROOT")).isTrue();
        assertThat(hasGrant(accessControl, "ALL_REPOSITORY")).isTrue();
    }

    private static void assertGitAndSshAcceptConnections(StartedOrion orion) throws IOException {
        assertThat(orion.gitPort()).isPositive();
        assertThat(orion.sshPort()).isPositive();
        try (Socket git = new Socket(orion.configuration().getTransport().getGit().getAddress(), orion.gitPort());
             Socket ssh = new Socket(orion.configuration().getTransport().getSsh().getAddress(), orion.sshPort())) {
            assertThat(git.isConnected()).isTrue();
            ssh.setSoTimeout(5_000);
            assertThat(new String(ssh.getInputStream().readNBytes(4), StandardCharsets.US_ASCII)).isEqualTo("SSH-");
        }
    }

    private static NativeGitRepository configurationRepository(StartedOrion orion) {
        return orion.repositoryProvider().find("bootstrap-config").valueOrFailure("repository");
    }

    private static String aclHead(Path orionRoot) {
        try (GitStorage storage = repositoryStorage(orionRoot);
             NativeGitRepository repository = storage.open(RepositoryName.parse("orion")).valueOrFailure("orion")) {
            String head = repository.refs().get(Constants.R_HEADS + BRANCH);
            assertThat(head).isNotNull();
            return head;
        }
    }

    private static byte[] readFileFromAclRepository(NativeGitRepository repository) throws IOException {
        try {
            try (pro.deta.orion.git.fileapi.GitFileAccess operation =
                         repository.ref(Constants.R_HEADS + BRANCH).open()) {
                return operation.entry(ACL_FILE).readBytes();
            }
        } catch (GitOperationException failure) {
            throw new IOException("Cannot read ACL repository", failure);
        }
    }

    private static GitStorage repositoryStorage(Path orionRoot) {
        return GitStorage.file(orionRoot.resolve("repos"), new pro.deta.orion.event.OrionEventManager());
    }

    private static byte[] readFileFromRepository(Path repositoryPath, String filePath) throws IOException {
        try (Repository repository = FileRepositoryBuilder.create(repositoryPath.toFile());
             RevWalk revWalk = new RevWalk(repository)) {
            ObjectId head = repository.resolve(Constants.R_HEADS + BRANCH);
            assertThat(head).isNotNull();
            var commit = revWalk.parseCommit(head);
            try (TreeWalk treeWalk = TreeWalk.forPath(repository, filePath, commit.getTree())) {
                assertThat(treeWalk).isNotNull();
                return repository.open(treeWalk.getObjectId(0)).getBytes();
            }
        }
    }

    private static void seedRemoteAclRepository(
            Path bareRepository,
            AccessControl accessControl) throws Exception {
        try (Git ignored = Git.init()
                .setBare(true)
                .setGitDir(bareRepository.toFile())
                .setInitialBranch(BRANCH)
                .call()) {
            // The bare repository is the remote ACL storage target.
        }

        Path seedWorktree = bareRepository.getParent().resolve("remote-acl-seed");
        try (Git seed = Git.init()
                .setDirectory(seedWorktree.toFile())
                .setInitialBranch(BRANCH)
                .call()) {
            Files.write(seedWorktree.resolve(ACL_FILE), serialize(accessControl));
            seed.add().addFilepattern(ACL_FILE).call();
            seed.commit()
                    .setAuthor("ACL Test", "acl@example.test")
                    .setCommitter("ACL Test", "acl@example.test")
                    .setMessage("seed remote ACL")
                    .call();
            seed.push()
                    .setRemote(bareRepository.toUri().toString())
                    .setRefSpecs(new RefSpec("refs/heads/" + BRANCH + ":refs/heads/" + BRANCH))
                    .call();
        }
    }

    private static byte[] serialize(AccessControl accessControl) throws IOException {
        try (var output = new java.io.ByteArrayOutputStream()) {
            OrionDocumentCodec.write(OrionDocument.withAccessControl(accessControl), output);
            return output.toByteArray();
        }
    }

    private static AccessControl deserialize(byte[] content) throws IOException {
        return OrionDocumentCodec.read(new ByteArrayInputStream(content)).system().accessControl();
    }

    private static AccessControl accessControlWithUsers(String... userIds) {
        AccessControl base = DefaultAccessControl.create("remote-root-password-hash");
        List<User> users = new ArrayList<>(base.users());
        for (String userId : userIds) {
            if (!"root".equalsIgnoreCase(userId)) {
                users.add(new User(userId, null, null, userId + "@example.test",
                        List.of(), List.of(), List.of()));
            }
        }
        return new AccessControl(users, base.roles(), base.grants());
    }

    private static Map<String, Object> validateOrionXml(StartedOrion orion, byte[] content) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) orion
                .httpUrl(OrionAccessControlSchemaRoute.URL_PATTERN)
                .openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/xml");
        connection.setFixedLengthStreamingMode(content.length);
        try (var output = connection.getOutputStream()) {
            output.write(content);
        }

        assertThat(connection.getResponseCode())
                .as("Orion schema validation endpoint")
                .isEqualTo(HttpURLConnection.HTTP_OK);
        assertThat(connection.getContentType()).startsWith("application/json");

        try (InputStream input = connection.getInputStream()) {
            @SuppressWarnings("unchecked")
            Map<String, Object> response = OBJECT_MAPPER.readValue(input, Map.class);
            return response;
        }
    }

    private static int postShutdown(StartedOrion orion, String token) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) orion.httpUrl("/api/admin/shutdown")
                .openConnection();
        connection.setRequestMethod("POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Authorization", TestBearerTokens.bearer(token));
        connection.setFixedLengthStreamingMode(0);
        try (var output = connection.getOutputStream()) {
            // Send an explicit empty POST body.
        }
        return connection.getResponseCode();
    }

    private static ServerSocket bindHttpPort(BootstrapConfiguration configuration) throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(false);
        socket.bind(new InetSocketAddress(
                InetAddress.getByName(configuration.getTransport().getHttp().getAddress()),
                configuration.getTransport().getHttp().getPort()));
        return socket;
    }

    private static void assertCanBindHttpPort(BootstrapConfiguration configuration) throws IOException {
        try (ServerSocket ignored = bindHttpPort(configuration)) {
            assertThat(ignored.isBound()).isTrue();
        }
    }

    private static boolean hasUser(AccessControl accessControl, String id) {
        for (User user : accessControl.users()) {
            if (id.equals(user.id())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasRole(AccessControl accessControl, String id) {
        for (Role role : accessControl.roles()) {
            if (id.equals(role.id())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasGrant(AccessControl accessControl, String id) {
        for (Grant grant : accessControl.grants()) {
            if (id.equals(grant.id())) {
                return true;
            }
        }
        return false;
    }

    private static BootstrapConfiguration serverConfiguration(Path orionRoot) throws IOException {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getBootstrap().setBaseDir(orionRoot.toString());
        configuration.getStorage().setLocation(orionRoot.resolve("repos").toUri().toString());
        configuration.getBootstrap().getConfiguration().setLocation("local:orion");
        configuration.getBootstrap().getConfiguration().setRef("refs/heads/" + BRANCH);

        TestPorts.configure(configuration);
        return configuration;
    }

    private static void pushToBareRepository(Path root) throws Exception {
        Path bareRepository = root.resolve("bare.git");
        Files.createDirectories(bareRepository);
        try (Git ignored = Git.init()
                .setBare(true)
                .setGitDir(bareRepository.toFile())
                .setInitialBranch(BRANCH)
                .call()) {
            // The bare repository is the target for a normal local push.
        }

        Path workTree = root.resolve("worktree");
        try (Git git = Git.init()
                .setDirectory(workTree.toFile())
                .setInitialBranch(BRANCH)
                .call()) {
            git.getRepository().getConfig().setString("user", null, "name", "Standalone JGit Test");
            git.getRepository().getConfig().setString("user", null, "email", "standalone-jgit@example.test");
            git.getRepository().getConfig().save();

            Files.writeString(workTree.resolve("README.md"), "standalone jgit push\n");
            git.add().addFilepattern("README.md").call();
            git.commit()
                    .setAuthor("Standalone JGit Test", "standalone-jgit@example.test")
                    .setCommitter("Standalone JGit Test", "standalone-jgit@example.test")
                    .setMessage("verify standalone jgit push")
                    .call();
            git.push()
                    .setRemote(bareRepository.toUri().toString())
                    .setRefSpecs(new RefSpec("refs/heads/" + BRANCH + ":refs/heads/" + BRANCH))
                    .call();
        }
    }

    private record StartedOrion(
            OrionComponent component,
            BootstrapConfiguration configuration,
            OrionApplicationLifecycle lifecycle,
            OrionAccessControlServiceImpl accessControlService,
            GitRepositories repositoryProvider,
            TestServerIdentityMaterial identity,
            int gitPort,
            int httpPort,
            int sshPort)
            implements AutoCloseable {
        private URL httpUrl(String path) throws IOException {
            return new URL(
                    "http",
                    configuration.getTransport().getHttp().getAddress(),
                    httpPort,
                    path);
        }

        @Override
        public void close() {
            try {
                lifecycle.shutdownApplication();
                lifecycle.waitForShutdown();
            } finally {
                identity.close();
            }
        }
    }

}
