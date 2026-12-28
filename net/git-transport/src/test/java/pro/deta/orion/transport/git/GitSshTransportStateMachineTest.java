package pro.deta.orion.transport.git;

import pro.deta.orion.config.OrionConfigurationEditor;

import pro.deta.orion.test.integration.TestConfiguration;

import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.acl.AccessControlAccess;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.config.hosts.HostConfigEntry;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.OrionAccessControlService;
import pro.deta.orion.auth.AuthenticationResult;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.auth.UserIdentity;
import pro.deta.orion.auth.SshCredential;
import pro.deta.orion.auth.SshCredentialListResult;
import pro.deta.orion.auth.TokenIssueResult;
import pro.deta.orion.auth.TokenRefreshResult;
import pro.deta.orion.auth.TokenAuthenticationResult;
import pro.deta.orion.command.CommandDispatcher;
import pro.deta.orion.command.CommandLineParser;
import pro.deta.orion.command.CommandNavigator;
import pro.deta.orion.command.CommandNode;
import pro.deta.orion.command.DefaultCommandDispatcher;
import pro.deta.orion.command.render.PlainCommandRenderer;
import pro.deta.orion.internal.OrionExecutor;
import pro.deta.orion.keymaterial.*;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.bootstrap.config.SshHostKeyReferenceConfig;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.lifecycle.state.StateTransitionFailedException;
import pro.deta.orion.transport.git.auth.OrionSshAuthenticator;
import pro.deta.orion.transport.git.command.SshCredentialCommandCatalog;
import pro.deta.orion.transport.git.ssh.SshCommandFactory;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.internal.ChangeMetadata;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.ERR;

class GitSshTransportStateMachineTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final OrionTestRuntime events = new OrionTestRuntime();
    @TempDir
    private Path tempDir;

    @Test
    void bindFailureMovesStateMachineToError() throws Exception {
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            GitSshTransportService service = service(occupied.getLocalPort());
            GitSshTransportStateMachine machine = new GitSshTransportStateMachine(() -> service);

            assertThrows(StateTransitionFailedException.class, machine::start);

            assertEquals(ERR, machine.currentState());
            assertFalse(service.isRunning());
        }
    }

    @Test
    void reportsTheDynamicallyBoundPortOnlyWhileRunning() throws Exception {
        GitSshTransportService service = service(0);
        service.onStart();

        assertTrue(service.boundPort() > 0);

        service.onStop();
        assertEquals(0, service.boundPort());
    }

    @Test
    void doesNotCreateALegacyHostKeyDirectory() throws Exception {
        GitSshTransportService service = service(0);

        service.onStart();

        assertFalse(Files.exists(tempDir.resolve("ssh-host-keys")));
    }

    @Test
    void servesTheConfiguredHostKey() throws Exception {
        KeyPair hostKey = keyPair();
        KeyPair clientKey = keyPair();
        GitSshTransportService service = service(0, new RecordingAccessControlService(clientKey),
                material(keyPair(), hostKey), "host-1");
        service.onStart();

        try (SshClient client = client(List.of(UserAuthPublicKeyFactory.INSTANCE));
             ClientSession session = connect(client, service.boundPort(), "alice")) {
            session.addPublicKeyIdentity(clientKey);
            session.auth().verify(5, TimeUnit.SECONDS);
            assertArrayEquals(hostKey.getPublic().getEncoded(), session.getServerKey().getEncoded());
        }
    }

    @Test
    void rejectsMissingHostKeyBeforeListening() throws Exception {
        OrionKeyMaterial keys = material(keyPair());
        GitSshTransportService service = service(0, new RecordingAccessControlService(null), keys, "missing");
        String revision = keys.revision();
        RuntimeException failure = assertThrows(RuntimeException.class, service::onStart);
        assertEquals("SSH host key reference not found: missing", failure.getCause().getMessage());
        assertFalse(service.isRunning());
        assertEquals(revision, keys.revision());
    }

    @Test
    void readsHostKeysForEachConnectionAndAcceptsSeveralKeysOfTheSameType() throws Exception {
        KeyPair first = keyPair();
        KeyPair second = keyPair();
        KeyPair clientKey = keyPair();
        OrionKeyMaterial keys = material(first, second);
        GitSshTransportService service = service(0, new RecordingAccessControlService(clientKey), keys);
        service.onStart();
        for (KeyPair expected : List.of(first, second)) {
            if (expected == second) {
                try (KeyMaterialOperation operation = keys.open(new VcRevision.Latest())) {
                    operation.delete(new KeyMaterialId("host-0", 1));
                    operation.commit(VcChangeDescription.EMPTY);
                }
            }
            try (SshClient client = client(List.of(UserAuthPublicKeyFactory.INSTANCE));
                 ClientSession session = connect(client, service.boundPort(), "alice")) {
                session.addPublicKeyIdentity(clientKey);
                session.auth().verify(5, TimeUnit.SECONDS);
                assertArrayEquals(expected.getPublic().getEncoded(), session.getServerKey().getEncoded());
            }
        }
    }

    @Test
    void disablesPasswordAuthenticationAndAcceptsNamedAndGitPublicKeys() throws Exception {
        KeyPair keyPair = keyPair();
        RecordingAccessControlService accessControl = new RecordingAccessControlService(keyPair);
        GitSshTransportService service = service(0, accessControl);
        service.onStart();

        assertPasswordAuthenticationFails(service.boundPort(), "alice", "accepted-by-legacy-authenticator");
        assertPublicKeyAuthenticationSucceeds(service.boundPort(), "alice", keyPair);
        assertPublicKeyAuthenticationSucceeds(service.boundPort(), "git", keyPair);
    }

    @Test
    void namedUserShellCannotStartAnOperatingSystemProcess() throws Exception {
        KeyPair keyPair = keyPair();
        Path marker = tempDir.resolve("os-shell-marker");
        GitSshTransportService service = service(0, new RecordingAccessControlService(keyPair));
        service.onStart();

        try (SshClient client = client(List.of(UserAuthPublicKeyFactory.INSTANCE));
             ClientSession session = connect(client, service.boundPort(), "alice")) {
            session.addPublicKeyIdentity(keyPair);
            session.auth().verify(5, TimeUnit.SECONDS);
            try (ChannelShell channel = session.createShellChannel()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                PipedInputStream shellInput = new PipedInputStream();
                try (PipedOutputStream clientInput = new PipedOutputStream(shellInput)) {
                    channel.setPtyType("dumb");
                    channel.setIn(shellInput);
                    channel.setOut(output);
                    channel.setErr(new ByteArrayOutputStream());
                    channel.open().verify(5, TimeUnit.SECONDS);
                    awaitContains(output, "[alice@orion] > ");

                    clientInput.write("help\n".getBytes(StandardCharsets.UTF_8));
                    clientInput.flush();
                    awaitContains(output, "\r\n\r[alice@orion] > ");
                    clientInput.write(("touch " + marker + "\n").getBytes(StandardCharsets.UTF_8));
                    clientInput.flush();
                    awaitContains(output, "UNKNOWN_COMMAND: Unknown command\n\r[alice@orion] > ");
                    clientInput.write("quit\n".getBytes(StandardCharsets.UTF_8));
                    clientInput.flush();
                }
                assertTrue(channel.waitFor(
                                EnumSet.of(ClientChannelEvent.CLOSED),
                                TimeUnit.SECONDS.toMillis(5))
                        .contains(ClientChannelEvent.CLOSED));

                assertFalse(Files.exists(marker));
                assertEquals(0, channel.getExitStatus());
                assertTrue(output.toString(StandardCharsets.UTF_8).contains("UNKNOWN_COMMAND"));
            }
        }
    }

    @Test
    void realExecAndInteractiveShellObserveAccountRemovalOnAnOpenConnection() throws Exception {
        KeyPair keyPair = keyPair();
        RecordingAccessControlService accessControl = new RecordingAccessControlService(keyPair);
        GitSshTransportService service = service(0, accessControl);
        service.onStart();

        try (SshClient client = client(List.of(UserAuthPublicKeyFactory.INSTANCE));
             ClientSession session = connect(client, service.boundPort(), "alice")) {
            session.addPublicKeyIdentity(keyPair);
            session.auth().verify(5, TimeUnit.SECONDS);
            try (ClientChannel exec = session.createExecChannel("/auth/key ls")) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                exec.setOut(output);
                exec.setErr(new ByteArrayOutputStream());
                exec.open().verify(5, TimeUnit.SECONDS);
                exec.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TimeUnit.SECONDS.toMillis(5));
                assertEquals(0, exec.getExitStatus());
                assertTrue(output.toString(StandardCharsets.UTF_8).contains("true"));
            }

            accessControl.currentIdentity = SecurityContext.ANONYMOUS;
            try (ClientChannel exec = session.createExecChannel("/auth/key ls")) {
                ByteArrayOutputStream error = new ByteArrayOutputStream();
                exec.setOut(new ByteArrayOutputStream());
                exec.setErr(error);
                exec.open().verify(5, TimeUnit.SECONDS);
                exec.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), TimeUnit.SECONDS.toMillis(5));
                assertTrue(error.toString(StandardCharsets.UTF_8).contains("ACCESS_DENIED"));
            }
            accessControl.currentIdentity = new InternalUserImpl("alice", List.of());

            try (ClientChannel shell = session.createShellChannel()) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                PipedInputStream shellInput = new PipedInputStream();
                try (PipedOutputStream clientInput = new PipedOutputStream(shellInput)) {
                    shell.setIn(shellInput);
                    shell.setOut(output);
                    shell.setErr(new ByteArrayOutputStream());
                    shell.open().verify(5, TimeUnit.SECONDS);
                    awaitContains(output, "[alice@orion] > ");
                    clientInput.write("/auth/key ls\r".getBytes(StandardCharsets.UTF_8));
                    clientInput.flush();
                    awaitContains(output, "true");
                    accessControl.currentIdentity = SecurityContext.ANONYMOUS;
                    clientInput.write("/auth/key ls\r".getBytes(StandardCharsets.UTF_8));
                    clientInput.flush();
                    awaitContains(output, "ACCESS_DENIED");
                    clientInput.write("quit\r".getBytes(StandardCharsets.UTF_8));
                    clientInput.flush();
                }
            }
        }
    }

    private static void awaitContains(ByteArrayOutputStream output, String expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!output.toString(StandardCharsets.UTF_8).contains(expected)) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Timed out waiting for terminal output: " + expected
                        + "; received: " + output.toString(StandardCharsets.UTF_8)
                                .replace("\r", "\\r").replace("\n", "\\n").replace("\u001b", "\\u001b"));
            }
            Thread.sleep(10);
        }
    }

    private GitSshTransportService service(int port) throws Exception {
        return service(port, new RecordingAccessControlService(null));
    }

    private GitSshTransportService service(
            int port,
            OrionAccessControlService accessControlService) throws Exception {
        return service(port, accessControlService, material(keyPair()));
    }

    private OrionKeyMaterial material(KeyPair... pairs) throws Exception {
        OrionKeyMaterial keys = OrionKeyMaterial.open(new KeyMaterialRepository(
                events.pkcs12Store("test-password".toCharArray()),
                new KeyMaterialCodec(KeyMaterialOptions.pkcs12("test-password".toCharArray())),
                events.unstartedEvents()));
        events.own(keys);
        try (KeyMaterialOperation operation = keys.open(new VcRevision.Latest())) {
            for (int i = 0; i < pairs.length; i++) {
                operation.material("host-" + i, Set.of(KeyMaterialPurpose.SSH_HOST),
                        KeyMaterialAlgorithm.RSA).keyPair(pairs[i]);
            }
            operation.commit(VcChangeDescription.EMPTY);
        }
        return keys;
    }

    private GitSshTransportService service(int port, OrionAccessControlService accessControlService,
            OrionKeyMaterial hostKeys, String... aliases) {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getBootstrap().setBaseDir(tempDir.toString());
        configuration.getTransport().getSsh().setEnabled(true);
        configuration.getTransport().getSsh().setAddress("127.0.0.1");
        configuration.getTransport().getSsh().setPort(port);
        for (String alias : aliases) {
            SshHostKeyReferenceConfig reference = new SshHostKeyReferenceConfig();
            reference.setAlias(alias);
            configuration.getTransport().getSsh().getHostKeys().add(reference);
        }
        OrionConfigurationEditor editor =
                new TestConfiguration(events).editor();
        CommandDispatcher dispatcher = new DefaultCommandDispatcher(
                new CommandLineParser(),
                new SshCredentialCommandCatalog(accessControlService, editor).commandTree(),
                new pro.deta.orion.command.CommandRowQuery());
        OrionExecutor executor = events.executor();
        events.own(executor::shutdownNow);
        SshCommandFactory commandFactory = new SshCommandFactory(executor,
                dispatcher,
                new PlainCommandRenderer(),
                null,
                null,
                accessControlService, editor, null);
        OrionShell shell = new OrionShell(
                dispatcher,
                new CommandNavigator(CommandNode.builder().build()),
                executor);
        OrionSshAuthenticator authenticator = new OrionSshAuthenticator(accessControlService, editor);
        GitSshTransportService service = new GitSshTransportService(
                configuration,
                commandFactory,
                shell,
                hostKeys,
                authenticator);
        events.own(service::onStop);
        return service;
    }

    private static void assertPasswordAuthenticationFails(int port, String username, String password)
            throws Exception {
        try (SshClient client = client(List.of(UserAuthPasswordFactory.INSTANCE))) {
            try (ClientSession session = connect(client, port, username)) {
                session.addPasswordIdentity(password);
                AuthFuture authentication = session.auth();
                assertThrows(IOException.class, () -> authentication.verify(5, TimeUnit.SECONDS));
            }
        }
    }

    private static void assertPublicKeyAuthenticationSucceeds(int port, String username, KeyPair keyPair)
            throws Exception {
        try (SshClient client = client(List.of(UserAuthPublicKeyFactory.INSTANCE))) {
            try (ClientSession session = connect(client, port, username)) {
                session.addPublicKeyIdentity(keyPair);
                session.auth().verify(5, TimeUnit.SECONDS);
                assertTrue(session.isAuthenticated());
            }
        }
    }

    private static SshClient client(List<org.apache.sshd.client.auth.UserAuthFactory> factories) {
        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
        client.setUserAuthFactories(factories);
        client.setAgentFactory(null);
        client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.start();
        return client;
    }

    private static ClientSession connect(SshClient client, int port, String username) throws Exception {
        HostConfigEntry host = new HostConfigEntry();
        host.setHost("127.0.0.1");
        host.setHostName("127.0.0.1");
        host.setPort(port);
        host.setUsername(username);
        host.setIdentitiesOnly(true);
        return client.connect(host, null, null)
                .verify(5, TimeUnit.SECONDS)
                .getSession();
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static final class RecordingAccessControlService implements OrionAccessControlService {
        private final KeyPair acceptedKey;
        private volatile UserIdentity currentIdentity = new InternalUserImpl("alice", List.of());

        private RecordingAccessControlService(KeyPair acceptedKey) {
            this.acceptedKey = acceptedKey;
        }

        @Override
        public AccessControlAccess createAccess(VcRevision revision, ChangeMetadata metadata) {
            throw new UnsupportedOperationException();
        }
        @Override
        public SshCredentialListResult listSshCredentials(String userId) {
            if (!"alice".equals(userId) || acceptedKey == null) {
                return SshCredentialListResult.success(List.of());
            }
            return SshCredentialListResult.success(List.of(new SshCredential(
                    org.apache.sshd.common.config.keys.KeyUtils.getKeyType(acceptedKey.getPublic()),
                    org.apache.sshd.common.config.keys.KeyUtils.getFingerPrint(acceptedKey.getPublic()))));
        }

        @Override
        public boolean userExists(String userName) {
            return "alice".equals(userName);
        }

        @Override
        public AuthenticationResult authenticateUser(String userName, byte[] credential) {
            return success();
        }

        @Override
        public AuthenticationResult authenticateSshUser(String userName, byte[] encodedPublicKey) {
            return "alice".equals(userName) && keyMatches(encodedPublicKey)
                    ? success()
                    : AuthenticationResult.failure("authentication failed");
        }

        @Override
        public AuthenticationResult authenticateGitSshKey(byte[] encodedPublicKey) {
            return keyMatches(encodedPublicKey)
                    ? success()
                    : AuthenticationResult.failure("authentication failed");
        }

        @Override
        public TokenAuthenticationResult verifyToken(byte[] token) {
            throw new UnsupportedOperationException();
        }

        @Override
        public TokenIssueResult authenticateUserAndIssueToken(
                String userName,
                byte[] credential,
                long expiresInSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public TokenRefreshResult refreshToken(
                AuthenticationResult.Success renewalAuthority,
                long expiresInSeconds) {
            throw new UnsupportedOperationException();
        }

        private boolean keyMatches(byte[] encodedPublicKey) {
            return acceptedKey != null
                    && Arrays.equals(acceptedKey.getPublic().getEncoded(), encodedPublicKey);
        }

        private AuthenticationResult success() {
            return AuthenticationResult.success(new InternalUserImpl("alice", () -> currentIdentity));
        }
    }
}
