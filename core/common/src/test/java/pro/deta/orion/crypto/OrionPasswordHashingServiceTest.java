package pro.deta.orion.crypto;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class OrionPasswordHashingServiceTest {
    private static final String PASSWORD = "root-password";

    @Test
    void argon2HashAcceptsOnlyTheOriginalPassword() {
        OrionPasswordHashingService service = new OrionPasswordHashingService();
        String hash = service.calculateHash(PASSWORD.toCharArray());
        assertThat(service.comparePassword(hash, PASSWORD.getBytes(StandardCharsets.UTF_8))).isTrue();
        assertThat(service.comparePassword(hash, "other-password".getBytes(StandardCharsets.UTF_8))).isFalse();
    }
}
