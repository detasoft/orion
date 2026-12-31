package pro.deta.orion.transport.client;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.channel.Channel;
import org.apache.sshd.common.channel.ChannelListener;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.util.io.PathUtils;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.command.CommandFactory;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SshTransportTest {
    private SshServer server;
    private PublicKey hostKey;

    @BeforeEach
    void start() throws IOException {
        server = SshServer.setUpDefaultServer();
        server.setHost("127.0.0.1");
        server.setPort(0);
        SimpleGeneratorHostKeyProvider keys = new SimpleGeneratorHostKeyProvider();
        server.setKeyPairProvider(keys);
        server.setPasswordAuthenticator((user, password, session) -> "git".equals(user) && "secret".equals(password));
        // Echoes the command line the server received, so the test sees the exact quoting.
        server.setCommandFactory((CommandFactory) (channel, command) -> new EchoCommand(command));
        server.start();
        hostKey = keys.loadKeys(null).iterator().next().getPublic();
    }

    @AfterEach
    void stop() throws IOException {
        server.stop(true);
    }

    @Test
    void leavesTheExecutableUnquotedAndQuotesEachArgument() throws Exception {
        try (TransportConnection command = ssh("secret", Set.of(PublicKeyEntry.toString(hostKey)))
                .exec(List.of("git-upload-pack", "/team/demo repository.git", "it's"))) {
            assertThat(new String(command.input().readAllBytes(), StandardCharsets.UTF_8))
                    .isEqualTo("git-upload-pack '/team/demo repository.git' 'it'\\''s'");
        }
    }

    @Test
    void connectorClosesOnlyTheSessionWhenAuthenticationSetupFails() throws Exception {
        Duration timeout = Duration.ofSeconds(5);
        AtomicReference<ClientSession> opened = new AtomicReference<>();
        IOException unavailable = new IOException("Password unavailable");
        try (SshClient client = SshClient.setUpDefaultClient()) {
            client.setServerKeyVerifier((session, address, key) -> hostKey.equals(key));
            client.start();
            assertThatThrownBy(() -> SshConnector.open(client, "git", server.getHost(), server.getPort(),
                    session -> {
                        opened.set(session);
                        throw unavailable;
                    }, timeout, timeout))
                    .isInstanceOfSatisfying(TransportException.class,
                            failure -> assertThat(failure.kind()).isEqualTo(TransportException.Kind.AUTHENTICATION))
                    .hasCause(unavailable);
            assertThat(opened.get().isClosed()).isTrue();

            try (ClientSession retry = SshConnector.open(client, "git", server.getHost(), server.getPort(),
                    session -> session.addPasswordIdentity("secret"), timeout, timeout)) {
                assertThat(retry.isAuthenticated()).isTrue();
            }
        }
    }

    @Test
    void reportsARejectedPasswordAsAuthenticationFailure() {
        CommandTransport transport = ssh("wrong", Set.of(PublicKeyEntry.toString(hostKey)));
        assertThatThrownBy(() -> transport.exec(List.of("true")))
                .isInstanceOfSatisfying(TransportException.class,
                        error -> assertThat(error.kind()).isEqualTo(TransportException.Kind.AUTHENTICATION));
    }

    @Test
    void reportsAnUnknownHostKeyWithTheKey() {
        CommandTransport transport = ssh("secret", Set.of());
        assertThatThrownBy(() -> transport.exec(List.of("true")))
                .isInstanceOfSatisfying(TransportException.class, error -> {
                    assertThat(error.kind()).isEqualTo(TransportException.Kind.HOST_KEY);
                    assertThat(error.rejectedHostKey()).contains(hostKey);
                });
    }

    @Test
    void ignoresTheDefaultKeysOfTheProcessUser(@TempDir Path home) throws Exception {
        KeyPair defaultKey = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        Path ssh = Files.createDirectories(home.resolve(".ssh"));
        Files.writeString(ssh.resolve("id_rsa"), "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(defaultKey.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        Files.setPosixFilePermissions(ssh.resolve("id_rsa"), PosixFilePermissions.fromString("rw-------"));
        Files.setPosixFilePermissions(ssh, PosixFilePermissions.fromString("rwx------"));
        server.setPublickeyAuthenticator((user, key, session) -> KeyUtils.compareKeys(defaultKey.getPublic(), key));
        PathUtils.setUserHomeFolderResolver(() -> home);
        try {
            CommandTransport transport = ssh("wrong", Set.of(PublicKeyEntry.toString(hostKey)));
            assertThatThrownBy(() -> transport.exec(List.of("true")).close())
                    .isInstanceOfSatisfying(TransportException.class,
                            error -> assertThat(error.kind()).isEqualTo(TransportException.Kind.AUTHENTICATION));
        } finally {
            PathUtils.setUserHomeFolderResolver(null);
        }
    }

    @Test
    void runsSeveralCommandsInOneSessionAndReturnsTheirExitStatus() throws Exception {
        try (SshSession session = sshTransport(Set.of(PublicKeyEntry.toString(hostKey))).connect(null, Duration.ofSeconds(10))) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            assertThat(session.execute("printf one", InputStream.nullInputStream(), out, OutputStream.nullOutputStream(),
                    Duration.ofSeconds(5))).isZero();
            assertThat(session.execute("exit 7", InputStream.nullInputStream(), OutputStream.nullOutputStream(),
                    OutputStream.nullOutputStream(), Duration.ofSeconds(5))).isEqualTo(7);
            assertThat(out.toString(StandardCharsets.UTF_8)).isEqualTo("printf one");
            assertThat(server.getActiveSessions()).hasSize(1);
        }
    }

    @Test
    void trustsOnlyTheExpectedHostKeyWhenNoKnownHostsAreConfigured() throws Exception {
        SshTransport transport = sshTransport(Set.of());
        try (SshSession ignored = transport.connect(hostKey, Duration.ofSeconds(10))) {
            assertThat(server.getActiveSessions()).hasSize(1);
        }
        PublicKey other = KeyPairGenerator.getInstance("EC").generateKeyPair().getPublic();
        assertThatThrownBy(() -> transport.connect(other, Duration.ofSeconds(10)))
                .isInstanceOfSatisfying(TransportException.class,
                        error -> assertThat(error.kind()).isEqualTo(TransportException.Kind.HOST_KEY));
    }

    @Test
    void timesOutWhileOpeningTheChannel() throws Exception {
        delayChannelOpen();
        assertCommandTimeout(Duration.ofMillis(80));
    }

    @Test
    void sharesOneTimeoutBetweenChannelOpenAndCommandCompletion() throws Exception {
        delayChannelOpen();
        server.setCommandFactory((channel, command) -> {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            return new EchoCommand(command);
        });
        assertCommandTimeout(Duration.ofMillis(450));
    }

    private void delayChannelOpen() {
        server.addChannelListener(new ChannelListener() {
            @Override
            public void channelInitialized(Channel channel) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(300));
            }
        });
    }

    private void assertCommandTimeout(Duration timeout) throws Exception {
        try (SshSession session = sshTransport(Set.of(PublicKeyEntry.toString(hostKey)))
                .connect(null, Duration.ofSeconds(5))) {
            assertThatThrownBy(() -> session.execute("echo", InputStream.nullInputStream(),
                    OutputStream.nullOutputStream(), OutputStream.nullOutputStream(), timeout))
                    .isInstanceOfSatisfying(TransportException.class,
                            error -> assertThat(error.kind()).isEqualTo(TransportException.Kind.TIMEOUT));
        }
    }

    @Test
    void endsARunningCommandWhenTheSessionLifetimeElapses() throws Exception {
        try (SshSession session = sshTransport(Set.of(PublicKeyEntry.toString(hostKey)))
                .connect(null, Duration.ofMillis(500))) {
            assertThatThrownBy(() -> session.execute("hang", InputStream.nullInputStream(),
                    OutputStream.nullOutputStream(), OutputStream.nullOutputStream(), Duration.ofSeconds(3)))
                    .isInstanceOfSatisfying(TransportException.class,
                            error -> assertThat(error.kind()).isEqualTo(TransportException.Kind.TIMEOUT))
                    .hasMessage("SSH session lifetime elapsed");
        }
    }

    @Test
    void rejectsAnExecutableNameThatNeedsQuoting() {
        assertThatThrownBy(() -> SshTransport.command(List.of("rm -rf", "x")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Executable name must match [A-Za-z0-9_./-]+");
    }

    private SshTransport sshTransport(Set<String> knownHosts) {
        return (SshTransport) ssh("secret", knownHosts);
    }

    private CommandTransport ssh(String password, Set<String> knownHosts) {
        return Transports.command(URI.create("ssh://git@127.0.0.1:" + server.getPort() + "/"),
                SshCredentials.password(password.toCharArray(), knownHosts), Duration.ofSeconds(30));
    }

    private static final class EchoCommand implements org.apache.sshd.server.command.Command {
        private final String received;
        private java.io.OutputStream output;
        private org.apache.sshd.server.ExitCallback exit;

        private EchoCommand(String received) { this.received = received; }

        @Override public void setInputStream(java.io.InputStream input) {}
        @Override public void setOutputStream(java.io.OutputStream output) { this.output = output; }
        @Override public void setErrorStream(java.io.OutputStream error) {}
        @Override public void setExitCallback(org.apache.sshd.server.ExitCallback exit) { this.exit = exit; }

        @Override
        public void start(org.apache.sshd.server.channel.ChannelSession channel,
                          org.apache.sshd.server.Environment environment) throws IOException {
            if ("hang".equals(received)) return;
            output.write(received.getBytes(StandardCharsets.UTF_8));
            output.flush();
            exit.onExit(received.startsWith("exit ") ? Integer.parseInt(received.substring(5)) : 0);
        }

        @Override public void destroy(org.apache.sshd.server.channel.ChannelSession channel) {}
    }
}
