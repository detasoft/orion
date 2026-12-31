package pro.deta.orion.transport.client;

import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CredentialsTest {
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
        GitHubAppCredentials credentials = new GitHubAppCredentials(() -> {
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
}
