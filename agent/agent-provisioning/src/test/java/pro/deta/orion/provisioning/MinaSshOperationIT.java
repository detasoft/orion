package pro.deta.orion.provisioning;

import pro.deta.orion.transport.client.SshCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Set;
import org.apache.sshd.common.config.keys.PublicKeyEntry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MinaSshOperationIT {
    @Test
    void verifiesHostAuthenticatesAndExchangesCommandInput(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        KeyPair client = keyPair();
        try (TestSshServer server = TestSshServer.start(root, host, client);
             MinaSshOperation operation = MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                     server.endpoint(), SshCredentials.keyPair(client, Set.of()), options())) {
            RemoteCommandResult result = operation.execute(
                    "read value; printf 'out:%s' \"$value\"; printf 'warning' >&2",
                    "payload\n".getBytes(StandardCharsets.UTF_8));

            assertThat(result.exitCode()).isZero();
            assertThat(result.stdoutText()).isEqualTo("out:payload");
            assertThat(result.stderrText()).isEqualTo("warning");
        }
    }

    @Test
    void rejectsAChangedHostKeyBeforeRunningCommands(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        KeyPair client = keyPair();
        try (TestSshServer server = TestSshServer.start(root, host, client)) {
            SshEndpoint wrong = new SshEndpoint(
                    server.endpoint().host(), server.endpoint().port(),
                    server.endpoint().username(), keyPair().getPublic());

            assertThatThrownBy(() -> MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                    wrong, SshCredentials.keyPair(client, Set.of()), options()))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.HOST_IDENTITY);
        }
    }

    @Test
    void classifiesAuthenticationFailure(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        try (TestSshServer server = TestSshServer.start(root, host, keyPair())) {
            assertThatThrownBy(() -> MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                    server.endpoint(), SshCredentials.keyPair(keyPair(), Set.of()), options()))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.AUTHENTICATION);
        }
    }

    @Test
    void verifiesCredentialHostKeysBeforeSendingPassword(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        char[] resolved = "secret".toCharArray();
        Set<String> knownHosts = Set.of(PublicKeyEntry.toString(host.getPublic()));
        try (TestSshServer server = TestSshServer.startWithPassword(root, host, keyPair(), "secret");
             SshCredentials wrong = SshCredentials.password("secret".toCharArray(),
                     Set.of(PublicKeyEntry.toString(keyPair().getPublic())));
             SshCredentials pinned = SshCredentials.password(resolved, knownHosts);
             SshCredentials right = SshCredentials.password(() -> resolved, knownHosts)) {
            assertThatThrownBy(() -> MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(), server.endpoint(), wrong, options()))
                    .isInstanceOfSatisfying(ProvisioningException.class,
                            failure -> assertThat(failure.failure()).isEqualTo(ProvisioningFailure.HOST_IDENTITY));
            assertThat(server.passwordAttempts()).isZero();
            SshEndpoint endpoint = server.endpoint();
            SshEndpoint conflicting = new SshEndpoint(
                    endpoint.host(), endpoint.port(), endpoint.username(), keyPair().getPublic());
            assertThatThrownBy(() -> MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(), conflicting, pinned, options()))
                    .isInstanceOfSatisfying(ProvisioningException.class,
                            failure -> assertThat(failure.failure()).isEqualTo(ProvisioningFailure.HOST_IDENTITY));
            assertThat(server.passwordAttempts()).isZero();
            try (MinaSshOperation operation = MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(), server.endpoint(), right, options())) {
                assertThat(operation.execute("printf ready", new byte[0]).stdoutText()).isEqualTo("ready");
                assertThat(server.passwordAttempts()).isOne();
                assertThat(resolved).containsOnly('\0');
            }
        }
    }

    @Test
    void authenticatesWithOnlyTheSuppliedBootstrapPassword(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        char[] caller = "bootstrap-secret".toCharArray();
        BootstrapPassword password = BootstrapPassword.copyAndClear(caller);
        try (TestSshServer server = TestSshServer.startWithPassword(
                root, host, keyPair(), "bootstrap-secret");
             MinaSshOperation operation = MinaSshOperation.openWithPassword(
                    TestSshServer.unavailableDecisions(), server.endpoint(), password, options())) {
            assertThat(operation.execute("printf ready", new byte[0]).stdoutText()).isEqualTo("ready");
            assertThat(server.passwordAttempts()).isEqualTo(1);
            assertThat(server.publicKeyAttempts()).isZero();
            assertThat(password.isCleared()).isTrue();
        }

        assertThat(caller).containsOnly('\0');
    }

    @Test
    void classifiesOneWrongPasswordAttemptAndClearsIt(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        BootstrapPassword password = BootstrapPassword.copyAndClear("wrong-secret".toCharArray());
        try (TestSshServer server = TestSshServer.startWithPassword(
                root, host, keyPair(), "expected-secret")) {
            assertThatThrownBy(() -> MinaSshOperation.openWithPassword(
                    TestSshServer.unavailableDecisions(),
                    server.endpoint(), password, options()))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.AUTHENTICATION);

            assertThat(server.passwordAttempts()).isEqualTo(1);
            assertThat(server.publicKeyAttempts()).isZero();
            assertThat(password.isCleared()).isTrue();
        }
    }

    @Test
    void rejectsHostBeforeTryingPasswordAndClearsIt(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        BootstrapPassword password = BootstrapPassword.copyAndClear("bootstrap-secret".toCharArray());
        try (TestSshServer server = TestSshServer.startWithPassword(
                root, host, keyPair(), "bootstrap-secret")) {
            SshEndpoint wrong = new SshEndpoint(
                    server.endpoint().host(),
                    server.endpoint().port(),
                    server.endpoint().username(),
                    keyPair().getPublic());

            assertThatThrownBy(() -> MinaSshOperation.openWithPassword(
                    TestSshServer.unavailableDecisions(), wrong, password, options()))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.HOST_IDENTITY);

            assertThat(server.passwordAttempts()).isZero();
            assertThat(password.isCleared()).isTrue();
        }
    }

    @Test
    void boundsCapturedOutput(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        KeyPair client = keyPair();
        try (TestSshServer server = TestSshServer.start(root, host, client);
             MinaSshOperation operation = MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                     server.endpoint(), SshCredentials.keyPair(client, Set.of()), options())) {
            RemoteCommandResult result = operation.execute(
                    "dd if=/dev/zero bs=20000 count=1 2>/dev/null | tr '\\000' x", new byte[0]);

            assertThat(result.stdout().length).isEqualTo(16 * 1024);
            assertThat(result.stdoutTruncated()).isTrue();
        }
    }

    @Test
    void wholeOperationWatchdogClosesAStalledSession(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        KeyPair client = keyPair();
        ProvisioningOptions shortOperation = new ProvisioningOptions(
                Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofSeconds(15), Duration.ofSeconds(2));
        try (TestSshServer server = TestSshServer.start(root, host, client);
             MinaSshOperation operation = MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                     server.endpoint(), SshCredentials.keyPair(client, Set.of()), shortOperation)) {
            assertThatThrownBy(() -> operation.execute("sleep 5", new byte[0]))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.TIMEOUT);
        }
    }

    @ParameterizedTest(name = "authentication {0} ms, operation {1} ms")
    @CsvSource({"50, 5000", "5000, 200"})
    void openingSessionHonorsBothDeadlines(long authenticationMillis, long operationMillis,
            @TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        KeyPair client = keyPair();
        ProvisioningOptions deadlines = new ProvisioningOptions(
                Duration.ofSeconds(1), Duration.ofMillis(authenticationMillis),
                Duration.ofSeconds(1), Duration.ofMillis(operationMillis));
        try (TestSshServer server = TestSshServer.start(
                root, host, client, Duration.ofMillis(500), Duration.ZERO)) {
            assertThatThrownBy(() -> MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                    server.endpoint(), SshCredentials.keyPair(client, Set.of()), deadlines))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.TIMEOUT);
        }
    }

    @Test
    void nativeChannelOpenDeadlineMapsToTimeout(@TempDir Path root) throws Exception {
        KeyPair host = keyPair();
        KeyPair client = keyPair();
        ProvisioningOptions nativeTimeout = new ProvisioningOptions(
                Duration.ofSeconds(1), Duration.ofSeconds(1),
                Duration.ofMillis(50), Duration.ofSeconds(5));
        try (TestSshServer server = TestSshServer.start(
                root, host, client, Duration.ZERO, Duration.ofMillis(250));
             MinaSshOperation operation = MinaSshOperation.open(
                    TestSshServer.unavailableDecisions(),
                     server.endpoint(), SshCredentials.keyPair(client, Set.of()), nativeTimeout)) {
            assertThatThrownBy(() -> operation.execute("printf complete", new byte[0]))
                    .isInstanceOf(ProvisioningException.class)
                    .extracting(error -> ((ProvisioningException) error).failure())
                    .isEqualTo(ProvisioningFailure.TIMEOUT);
        }
    }

    private static ProvisioningOptions options() {
        return new ProvisioningOptions(
                Duration.ofSeconds(2), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofSeconds(5));
    }

    private static KeyPair keyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }
}
