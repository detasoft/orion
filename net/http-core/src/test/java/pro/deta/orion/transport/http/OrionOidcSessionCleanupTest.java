package pro.deta.orion.transport.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionOidcSessionCleanupTest {
    @TempDir
    Path directory;

    @Test
    void preservesPrimaryFailureWhenTemporaryFileRemovalAlsoFails() throws Exception {
        Path temporary = Files.createDirectory(directory.resolve("temporary"));
        Files.writeString(temporary.resolve("blocker"), "blocked");
        for (Throwable primary : List.of(new IOException("write failed"),
                new IllegalStateException("persistence failed"), new AssertionError("unexpected failure"))) {
            assertThatThrownBy(() -> {
                try {
                    throw primary;
                } finally {
                    OrionOidcRoute.removeTemporarySessionFile(temporary, primary);
                }
            }).isSameAs(primary);
            assertThat(primary.getSuppressed()).singleElement().isInstanceOf(DirectoryNotEmptyException.class);
        }
    }

    @Test
    void reportsCleanupFailureWhenThereIsNoPrimaryFailure() throws Exception {
        Path temporary = Files.createDirectory(directory.resolve("temporary"));
        Files.writeString(temporary.resolve("blocker"), "blocked");

        assertThatThrownBy(() -> OrionOidcRoute.removeTemporarySessionFile(temporary, null))
                .isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("Cannot remove temporary session file")
                .hasCauseInstanceOf(DirectoryNotEmptyException.class);
    }

    @Test
    void removesTemporaryFileAndToleratesAnAlreadyMovedFile() throws Exception {
        Path temporary = Files.writeString(directory.resolve("temporary"), "encrypted session");
        IOException primary = new IOException("move failed");

        OrionOidcRoute.removeTemporarySessionFile(temporary, primary);
        OrionOidcRoute.removeTemporarySessionFile(temporary, null);
        OrionOidcRoute.removeTemporarySessionFile(null, primary);

        assertThat(temporary).doesNotExist();
        assertThat(primary.getSuppressed()).isEmpty();
    }
}
