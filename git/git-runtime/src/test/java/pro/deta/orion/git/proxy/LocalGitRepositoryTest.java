package pro.deta.orion.git.proxy;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalGitRepositoryTest {
    @TempDir
    private Path tempDir;

    @Test
    void initializesAnEmptyBareRepositoryAndReopensIt() throws Exception {
        Path directory = tempDir.resolve("new.git");
        LocalGitRepository.openOrInitialize(directory, true);
        LocalGitRepository.openOrInitialize(directory, false);
        try (Git git = Git.open(directory.toFile())) {
            assertThat(git.getRepository().isBare()).isTrue();
            assertThat(git.getRepository().getFullBranch()).isEqualTo("refs/heads/main");
        }
    }

    @Test
    void reopensAnExistingConfigurationWorktreeWithoutChangingItsCommitOrContent() throws Exception {
        Path directory = tempDir.resolve("configuration");
        Path configuration = directory.resolve("config/orion.xml");
        try (Git git = Git.init().setDirectory(directory.toFile()).setInitialBranch("configuration").call()) {
            Files.createDirectories(configuration.getParent());
            Files.writeString(configuration, "persisted ACL");
            git.add().addFilepattern("config/orion.xml").call();
            String commit = git.commit().setMessage("seed configuration")
                    .setAuthor("Test", "test@example.test").call().name();
            LocalGitRepository.openOrInitialize(directory, false);
            LocalGitRepository.openOrInitialize(directory, true);
            assertThat(git.getRepository().resolve("HEAD").name()).isEqualTo(commit);
            assertThat(git.getRepository().getFullBranch()).isEqualTo("refs/heads/configuration");
            assertThat(Files.readString(configuration)).isEqualTo("persisted ACL");
        }
    }

    @Test
    void rejectsAnInvalidBareRepositoryWhenGitExitsWithAnError() throws Exception {
        Path head = Files.writeString(tempDir.resolve("HEAD"), "invalid");

        assertThatThrownBy(() -> LocalGitRepository.openOrInitialize(tempDir, true))
                .isInstanceOf(IOException.class)
                .hasMessage("Cannot open or initialize local Git repository");
        assertThat(Files.readString(head)).isEqualTo("invalid");
    }

    @Test
    void rejectsOrdinaryFilesAndDoesNotCreateWhenDisabled() throws Exception {
        Path directory = tempDir.resolve("ordinary");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("orion.xml"), "preserve");
        assertThatThrownBy(() -> LocalGitRepository.openOrInitialize(directory, true))
                .isInstanceOf(IOException.class);
        assertThat(Files.readString(directory.resolve("orion.xml"))).isEqualTo("preserve");
        Path absent = tempDir.resolve("absent.git");
        assertThatThrownBy(() -> LocalGitRepository.openOrInitialize(absent, false))
                .isInstanceOf(IOException.class);
        assertThat(absent).doesNotExist();
    }
}
