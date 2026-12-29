package pro.deta.orion.credentials;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Set;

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
    void borrowsSshKeyPairUntilClose() throws Exception {
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        SshCredentials credentials = SshCredentials.keyPair(key, Set.of());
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
