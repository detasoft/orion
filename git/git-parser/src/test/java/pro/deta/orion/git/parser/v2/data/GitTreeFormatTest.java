package pro.deta.orion.git.parser.v2.data;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class GitTreeFormatTest {
    @Test
    void rejectsNulOnlyInsideTheName() {
        byte[] bytes = {'/', 'a', 0, 'b', '/'};
        assertThat(GitTreeFormat.isValidName(bytes, 1, 2)).isTrue();
        assertThat(GitTreeFormat.isValidName(bytes, 1, 4)).isFalse();
    }
}
