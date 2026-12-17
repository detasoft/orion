package pro.deta.orion.git.parser.v2.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.parser.v2.id.ObjectId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

class GitTreeFormatTest {
    @Test
    void sortsOnlyDirectoriesWithATrailingSlash() {
        assertThat(GitTreeFormat.compare("a", FileMode.GITLINK, "a.c", FileMode.REGULAR_FILE)).isNegative();
        assertThat(GitTreeFormat.compare("a.c", FileMode.REGULAR_FILE, "a", FileMode.TREE)).isNegative();
        assertThat(GitTreeFormat.compare("a", FileMode.TREE, "a0", FileMode.REGULAR_FILE)).isNegative();
        assertThat(GitTreeFormat.compare("a", FileMode.TREE, "a", FileMode.REGULAR_FILE)).isPositive();
        assertThat(GitTreeFormat.compare("a", FileMode.SYMLINK, "a", FileMode.REGULAR_FILE)).isZero();
    }

    @Test
    void writesRawNameWithoutUtf8Conversion() {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ObjectId id = new ObjectId("31".repeat(20));
        GitTreeFormat.writeEntry(output, FileMode.TREE, "café", id);
        assertThat(output.toByteArray()).isEqualTo(
                ("40000 café\0" + "1".repeat(20)).getBytes(StandardCharsets.ISO_8859_1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", "..", "a/b", "a\0b", "a\u0100", "a\u0141"})
    void rejectsInvalidRawNameBeforeWritingAnyBytes(String name) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.write(42);
        ObjectId id = new ObjectId(new byte[20]);
        assertThatThrownBy(() -> GitTreeFormat.writeEntry(output, FileMode.REGULAR_FILE, name, id))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(output.toByteArray()).containsExactly(42);
    }

    @ParameterizedTest
    @ValueSource(ints = {20, 32})
    void readsSplitIdsAndLeavesTheNextObjectUntouched(int width) throws IOException {
        ObjectId tree = new ObjectId(new byte[width]);
        String first = "100664 a\0" + "1".repeat(width);
        String second = "100755 b\0" + "2".repeat(width);
        String data = first + second;
        int split = first.length() - 1;
        List<byte[]> names = new ArrayList<>();
        List<ObjectId> ids = new ArrayList<>();
        try (SequenceInputStream input = new SequenceInputStream(
                bytes(data.substring(0, split)), bytes(data.substring(split) + "!"))) {
            GitTreeFormat.read(tree, data.length(), input, (mode, name, id) -> {
                names.add(name);
                ids.add(id);
            });
            assertThat(input.read()).isEqualTo('!');
        }
        assertThat(names).containsExactly(new byte[]{'a'}, new byte[]{'b'});
        assertThat(ids).containsExactly(new ObjectId("31".repeat(width)), new ObjectId("32".repeat(width)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"100644", "100644 a", "100644 a\0" + "1234567890123456789"})
    void neverBorrowsBytesFromTheNextObject(String truncated) {
        ObjectId tree = new ObjectId(new byte[20]);
        ByteArrayInputStream input = bytes(truncated + "!");
        assertThatThrownBy(() -> GitTreeFormat.read(tree, truncated.length(), input,
                (mode, name, id) -> fail("Incomplete entry delivered")))
                .isInstanceOf(IOException.class).hasMessageContaining(tree.toHex());
        assertThat(input.available()).isPositive();
    }

    @Test
    void rejectsPhysicalEofInsideId() {
        ObjectId tree = new ObjectId(new byte[20]);
        String header = "100644 a\0";
        assertThatThrownBy(() -> GitTreeFormat.read(tree, header.length() + 20, bytes(header + "1"),
                (mode, name, id) -> fail("Incomplete entry delivered")))
                .isInstanceOf(IOException.class).hasMessageContaining(tree.toHex());
    }

    private static ByteArrayInputStream bytes(String data) {
        return new ByteArrayInputStream(data.getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void rejectsNulOnlyInsideTheName() {
        byte[] bytes = {'/', 'a', 0, 'b', '/'};
        assertThat(GitTreeFormat.isValidName(bytes, 1, 2)).isTrue();
        assertThat(GitTreeFormat.isValidName(bytes, 1, 4)).isFalse();
    }
}
