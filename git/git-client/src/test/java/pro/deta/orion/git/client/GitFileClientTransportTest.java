package pro.deta.orion.git.client;

import pro.deta.orion.transport.client.Credentials;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitFileClientTransportTest {
    @TempDir
    private Path tempDir;

    @Test
    void initializesAnEmptyBareRepositoryAndReopensIt() throws Exception {
        Path directory = tempDir.resolve("new.git");
        GitFileClientTransport.openOrInitialize(directory, true);
        GitFileClientTransport.openOrInitialize(directory, false);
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
            GitFileClientTransport.openOrInitialize(directory, false);
            GitFileClientTransport.openOrInitialize(directory, true);
            assertThat(git.getRepository().resolve("HEAD").name()).isEqualTo(commit);
            assertThat(git.getRepository().getFullBranch()).isEqualTo("refs/heads/configuration");
            assertThat(Files.readString(configuration)).isEqualTo("persisted ACL");
        }
    }

    @Test
    void rejectsAnInvalidBareRepositoryWhenGitExitsWithAnError() throws Exception {
        Path head = Files.writeString(tempDir.resolve("HEAD"), "invalid");

        assertThatThrownBy(() -> GitFileClientTransport.openOrInitialize(tempDir, true))
                .isInstanceOf(java.io.IOException.class)
                .hasMessage("Cannot open or initialize local Git repository");
        assertThat(Files.readString(head)).isEqualTo("invalid");
    }

    @Test
    void rejectsOrdinaryFilesAndDoesNotCreateWhenDisabled() throws Exception {
        Path directory = tempDir.resolve("ordinary");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("orion.xml"), "preserve");
        assertThatThrownBy(() -> GitFileClientTransport.openOrInitialize(directory, true))
                .isInstanceOf(java.io.IOException.class);
        assertThat(Files.readString(directory.resolve("orion.xml"))).isEqualTo("preserve");
        Path absent = tempDir.resolve("absent.git");
        assertThatThrownBy(() -> GitFileClientTransport.openOrInitialize(absent, false))
                .isInstanceOf(java.io.IOException.class);
        assertThat(absent).doesNotExist();
    }

    @Test
    void discoversRefsThroughLocalUploadPackProcess() throws Exception {
        Path worktree = tempDir.resolve("seed");
        Path bare = tempDir.resolve("upstream.git");
        try (Git seed = Git.init().setDirectory(worktree.toFile()).setInitialBranch("main").call()) {
            Files.writeString(worktree.resolve("orion.xml"), "configuration");
            seed.add().addFilepattern("orion.xml").call();
            seed.commit().setMessage("seed").setAuthor("Test", "test@example.invalid").call();
            try (Git ignored = Git.cloneRepository()
                    .setURI(worktree.toUri().toString())
                    .setDirectory(bare.toFile())
                    .setBare(true)
                    .call()) {
                // Bare fixture is ready.
            }
        }

        GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                bare.toUri(), new GitFileClientTransport(), GitClientOptions.defaults())
                .discover(GitClientService.UPLOAD_PACK);

        assertThat(result).isInstanceOf(GitClientResult.Success.class);
        assertThat(((GitClientResult.Success<GitRemoteAdvertisement>) result).value().refs())
                .extracting(GitRemoteAdvertisement.Ref::name)
                .contains("refs/heads/main");
    }

    @Test
    void reportsUnavailableRepositoryWithoutEchoingItsPath() {
        Path missing = tempDir.resolve("secret-named-missing.git");

        GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                missing.toUri(), new GitFileClientTransport(), GitClientOptions.defaults())
                .discover(GitClientService.UPLOAD_PACK);

        assertThat(result).isInstanceOf(GitClientResult.Failed.class);
        GitClientFailure failure = ((GitClientResult.Failed<GitRemoteAdvertisement>) result).failure();
        assertThat(failure.kind()).isEqualTo(GitClientFailure.Kind.TRANSPORT_UNAVAILABLE);
        assertThat(failure.message()).doesNotContain("secret-named-missing");
    }

    @Test
    void remoteTransportDispatchesFileUris() throws Exception {
        Path bare = createRepository("dispatch");
        GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.FILE, null, Credentials.none());

        GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                bare.toUri(), transport, GitClientOptions.defaults())
                .discover(GitClientService.UPLOAD_PACK);

        assertThat(result).isInstanceOf(GitClientResult.Success.class);
    }

    private Path createRepository(String name) throws Exception {
        Path worktree = tempDir.resolve(name + "-seed");
        Path bare = tempDir.resolve(name + ".git");
        try (Git seed = Git.init().setDirectory(worktree.toFile()).setInitialBranch("main").call()) {
            Files.writeString(worktree.resolve("orion.xml"), "configuration");
            seed.add().addFilepattern("orion.xml").call();
            seed.commit().setMessage("seed").setAuthor("Test", "test@example.invalid").call();
            try (Git ignored = Git.cloneRepository()
                    .setURI(worktree.toUri().toString())
                    .setDirectory(bare.toFile())
                    .setBare(true)
                    .call()) {
                // Bare fixture is ready.
            }
        }
        return bare;
    }
}
