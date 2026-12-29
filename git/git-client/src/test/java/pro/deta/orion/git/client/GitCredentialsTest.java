package pro.deta.orion.git.client;

import org.junit.jupiter.api.Test;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitCredentialsTest {
    @Test
    void borrowsSshKeyPairUntilClose() throws Exception {
        KeyPair key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        SshGitCredentials credentials = SshGitCredentials.keyPair(() -> key, Set.of());
        try (credentials) {
            assertThat(credentials.kind()).isEqualTo(GitCredentialKind.PRIVATE_KEY);
            assertThat(credentials.keyPair()).isSameAs(key);
            assertThat(credentials.copyCharacters()).isEmpty();
        }
        assertThatThrownBy(credentials::keyPair).isInstanceOf(IllegalStateException.class);
        assertThat(key.getPrivate().isDestroyed()).isFalse();
    }

    @Test
    void ownsItsSecretAndReturnsIndependentCopies() throws Exception {
        char[] source = "password".toCharArray();
        try (GitCredentials credentials = HttpGitCredentials.basic("user", source)) {
            source[0] = '!';
            char[] copy = credentials.copyCharacters();
            assertThat(copy).isEqualTo("password".toCharArray());
            copy[0] = '?';
            assertThat(credentials.copyCharacters()).isEqualTo("password".toCharArray());
            assertThat(credentials.kind()).isEqualTo(GitCredentialKind.PASSWORD);
            assertThat(credentials.username()).isEqualTo("user");
            assertThat(credentials.toString()).doesNotContain("password");
        }
    }

    @Test
    void refusesSecretAccessAfterClose() {
        GitCredentials credentials = HttpGitCredentials.basic("", "secret".toCharArray());
        credentials.close();
        credentials.close();

        assertThatThrownBy(credentials::copyCharacters)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("secret");
    }

    @Test
    void allowsAnEmptyPassword() throws Exception {
        try (GitCredentials credentials = HttpGitCredentials.basic("user", new char[0])) {
            assertThat(credentials.copyCharacters()).isEmpty();
        }
    }

    @Test
    void rejectsMissingSecret() {
        assertThatThrownBy(() -> HttpGitCredentials.token(new char[0]))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> SshGitCredentials.privateKey(new char[0], Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GitHubGitCredentials(new char[0]))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
