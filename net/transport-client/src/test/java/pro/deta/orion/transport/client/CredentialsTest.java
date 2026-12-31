package pro.deta.orion.transport.client;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.apache.sshd.client.session.ClientSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialCodec;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeyMaterialRepository;
import pro.deta.orion.keymaterial.KeySpec;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.test.util.OrionTestRuntime;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class CredentialsTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    @Test
    void clearsBasicAuthenticationBytesAfterEncodingTheRemainingBuffer() {
        byte[] bytes = "skipuser:password".getBytes(StandardCharsets.UTF_8);
        ByteBuffer credentials = ByteBuffer.wrap(bytes);
        credentials.position(4);

        assertThat(HttpCredentials.basicAuthorization(credentials))
                .isEqualTo("Basic dXNlcjpwYXNzd29yZA==");
        assertThat(bytes).containsOnly((byte) 0);
    }

    @Test
    void concurrentTokenRequestsDoNotBlockEachOtherOrClose() throws Exception {
        URI uri = URI.create("https://github.com/org/repo.git");
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        GitHubCredentials credentials = new GitHubCredentials(() -> {
            started.countDown();
            release.await();
            return "token".toCharArray();
        });
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<HttpRequest.Builder> first = workers.submit(() -> credentials.request(uri));
            Future<HttpRequest.Builder> second = workers.submit(() -> credentials.request(uri));
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                workers.submit(credentials::close).get(2, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            assertThat(first.get().build().uri()).isEqualTo(uri);
            assertThat(second.get().build().uri()).isEqualTo(uri);
            assertThatThrownBy(() -> credentials.request(uri)).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void borrowsSshKeyPairUntilClose() throws Exception {
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        SshCredentials.Key credentials = (SshCredentials.Key) SshCredentials.keyPair(key, Set.of());
        try (credentials) {
            assertThat(credentials.keyPair()).isNotSameAs(key);
            assertThat(credentials.keyPair().getPrivate()).isSameAs(key.getPrivate());
        }
        assertThatThrownBy(credentials::keyPair).isInstanceOf(IllegalStateException.class);
        assertThat(key.getPrivate().isDestroyed()).isFalse();
    }

    @Test
    void ownsItsSecretAndReturnsIndependentCopies() throws Exception {
        char[] source = "password".toCharArray();
        try (Credentials credentials = HttpCredentials.basic("user", source)) {
            source[0] = '!';
            char[] copy = credentials.copyCharacters(true);
            assertThat(copy).isEqualTo("password".toCharArray());
            copy[0] = '?';
            assertThat(credentials.copyCharacters(true)).isEqualTo("password".toCharArray());
            assertThat(credentials.toString()).doesNotContain("password");
        }
    }

    @Test
    void refusesSecretAccessAfterClose() {
        Credentials credentials = HttpCredentials.basic("user", "secret".toCharArray());
        credentials.close();
        credentials.close();

        assertThatThrownBy(() -> credentials.copyCharacters(true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("secret");
    }

    @Test
    void allowsAnEmptyPassword() throws Exception {
        try (Credentials credentials = HttpCredentials.basic("user", new char[0])) {
            assertThat(credentials.copyCharacters(true)).isEmpty();
        }
    }

    @Test
    void rejectsMissingSecret() {
        assertThatThrownBy(() -> HttpCredentials.token(new char[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SshCredentials.privateKey(new char[0], Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GitHubCredentials(new char[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test
    void readsTheDefaultOpenSshPrivateKeyFormat() throws Exception {
        String key = """
                -----BEGIN OPENSSH PRIVATE KEY-----
                b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW
                QyNTUxOQAAACANWggeXxSkfBYfXa+LT4tgfqOc27O2aqe/qo+v+ge9OQAAAIhTyse2U8rH
                tgAAAAtzc2gtZWQyNTUxOQAAACANWggeXxSkfBYfXa+LT4tgfqOc27O2aqe/qo+v+ge9OQ
                AAAECg35oJYq/x1Xmey/usVTHIs8RFzDJLoieVgjtsPKRxDA1aCB5fFKR8Fh9dr4tPi2B+
                o5zbs7Zqp7+qj6/6B705AAAAAAECAwQF
                -----END OPENSSH PRIVATE KEY-----
                """;
        try (SshCredentials credentials = SshCredentials.privateKey(key.toCharArray(), Set.of())) {
            ClientSession session = mock(ClientSession.class);
            credentials.configure(session);
            verify(session).addPublicKeyIdentity(argThat(pair -> pair.getPrivate() != null));
        }
    }

    @Test
    void namedSshKeyChecksTheSelectedVersionAndPurposeAtEachConnection() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("password".toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     runtime.pkcs12Store("password".toCharArray()), new KeyMaterialCodec(options),
                     runtime.unstartedEvents()))) {
            SshCredentials latest = SshCredentials.kms(material, new KeyMaterialId("deploy", 0), Set.of());
            KeyMaterialId first = material.generate("deploy",
                    KeySpec.of(Set.of(KeyMaterialPurpose.SSH_CLIENT), KeyMaterialAlgorithm.ED25519, 0));
            KeyMaterialId host = material.generate("host",
                    KeySpec.of(Set.of(KeyMaterialPurpose.SSH_HOST), KeyMaterialAlgorithm.ED25519, 0));
            ClientSession session = mock(ClientSession.class);
            latest.configure(session);
            PublicKey expected = material.read(first).keyPair().getPublic();
            verify(session).addPublicKeyIdentity(argThat(pair -> expected.equals(pair.getPublic())));
            SshCredentials missing = SshCredentials.kms(material, new KeyMaterialId("deploy", 2), Set.of());
            assertThatThrownBy(() -> missing.configure(session))
                    .hasRootCauseInstanceOf(GeneralSecurityException.class);
            SshCredentials wrongPurpose = SshCredentials.kms(material, host, Set.of());
            assertThatThrownBy(() -> wrongPurpose.configure(session)).rootCause()
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("Key is not authorized for SSH_CLIENT");

            KeyMaterialId rotated = material.rotate(first);
            ClientSession next = mock(ClientSession.class);
            latest.configure(next);
            PublicKey updated = material.read(rotated).keyPair().getPublic();
            verify(next).addPublicKeyIdentity(argThat(pair -> updated.equals(pair.getPublic())));
            material.delete(rotated);
            material.delete(first);
            assertThatThrownBy(() -> latest.configure(session)).rootCause()
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("deploy");
        }
    }
}
