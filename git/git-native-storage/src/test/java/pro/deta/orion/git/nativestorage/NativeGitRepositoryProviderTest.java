package pro.deta.orion.git.nativestorage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NativeGitRepositoryProviderTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void physicalDataIsAccessibleOnlyWhileRegistered(@TempDir Path directory) {
        GitStorage storage = GitStorage.file(directory, testRuntime.events());
        try (GitRepositories repositories = GitRepositories.empty(storage)) {
            NativeGitRepository local = repositories.openBacking("team/repo");
            repositories.register(RepositoryName.BOOTSTRAP_CONFIG, local);
            assertThat(repositories.registeredProjects()).isEmpty();
            assertThat(repositories.find("team/repo").isFailure()).isTrue();
            assertThat(repositories.create("other").isFailure()).isTrue();
            assertThat(storage.exists(RepositoryName.parse("other"))).isFalse();
            repositories.registerProjects(Map.of("team/repo", storage));
            assertThat(repositories.registeredProjects()).containsExactly("team/repo");
            assertThat(repositories.find("team%2Frepo").valueOrFailure("project")).isSameAs(local);
            repositories.registerProjects(Map.of());
            assertThat(repositories.exists("team/repo")).isFalse();
            assertThat(repositories.find("team/repo")).isInstanceOf(Result.Failure.class);
            assertThat(repositories.find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("bootstrap"))
                    .isSameAs(local);
            assertThat(storage.exists(RepositoryName.parse("team/repo"))).isTrue();
        }
    }

    @Test
    void retainsOneFileHandleAndFindsItAfterCreation(@TempDir Path directory) {
        try (GitRepositories provider =
                new GitRepositories(
                        new FileRepositorySource(directory, testRuntime.events()))) {
            NativeGitRepository created = provider.create("team/repo").valueOrFailure("create");
            assertThat(provider.find("team/repo").valueOrFailure("find")).isSameAs(created);
            assertThat(provider.registeredProjects()).containsExactly("team/repo");
            assertThat(provider.create("team/repo")).isInstanceOf(Result.Failure.class);
        }
        try (GitRepositories reopened =
                new GitRepositories(
                        new FileRepositorySource(directory, testRuntime.events()))) {
            assertThat(reopened.exists("team/repo")).isTrue();
            assertThat(reopened.find("team/repo").valueOrFailure("reopen").name()).isEqualTo("team/repo");
        }
    }

    @Test
    void inMemorySourceDoesNotKeepASecondRepositoryRegistry() {
        GitStorage source = new InMemoryRepositorySource(testRuntime.events());
        try (GitRepositories provider = new GitRepositories(source)) {
            assertThat(provider.find("team/repo")).isInstanceOf(Result.Failure.class);
            NativeGitRepository created = provider.create("team/repo").valueOrFailure("create");
            assertThat(source.exists(RepositoryName.parse("team/repo"))).isFalse();
            assertThat(provider.find("team/repo").valueOrFailure("find")).isSameAs(created);
            assertThat(provider.registeredProjects()).containsExactly("team/repo");
        }
    }

    @Test
    void closesBackingAndSourceEvenWhenBothHandlesThrowTheSameFailure() {
        List<String> closed = new ArrayList<>();
        RuntimeException handleFailure = new IllegalStateException("handle");
        RuntimeException sourceFailure = new IllegalStateException("source");
        GitStorage source = new GitStorage() {
            @Override
            public boolean exists(RepositoryName name) {
                return true;
            }

            @Override
            public Result<NativeGitRepository> open(RepositoryName name) {
                return new Result.Success<>(failingHandle("backing", closed, handleFailure));
            }

            @Override
            public Result<NativeGitRepository> create(RepositoryName name) {
                throw new AssertionError("Unexpected creation");
            }

            @Override
            public void close() {
                closed.add("source");
                throw sourceFailure;
            }
        };
        GitRepositories provider = new GitRepositories(source);
        provider.openBacking("repo");
        provider.register("repo", failingHandle("view", closed, handleFailure));

        assertThatThrownBy(provider::close).isSameAs(handleFailure);
        provider.close();
        assertThat(closed).containsExactly("view", "backing", "source");
        assertThat(handleFailure.getSuppressed()).containsExactly(sourceFailure);
    }

    private NativeGitRepository failingHandle(String label, List<String> closed, RuntimeException failure) {
        NativeGitRepository handle = NativeGitRepository.createInMemory(
                RepositoryName.parse("repo"), testRuntime.events());
        return new NativeGitRepository("repo", handle) {
            @Override
            public void close() {
                super.close();
                closed.add(label);
                throw failure;
            }
        };
    }

    @Test
    void opensCacheCreatedByAnotherOwnerDuringBootstrap() {
        AtomicInteger opens = new AtomicInteger();
        NativeGitRepository cached =
                NativeGitRepository.createInMemory(
                        RepositoryName.parse("bootstrap"), testRuntime.events());
        GitStorage backing = new GitStorage() {
            @Override
            public boolean exists(RepositoryName name) {
                return true;
            }

            @Override
            public Result<NativeGitRepository> open(RepositoryName name) {
                return opens.incrementAndGet() == 1
                        ? new Result.Failure<>(Result.FailureCode.NOT_FOUND, "Not visible yet")
                        : new Result.Success<>(cached);
            }

            @Override
            public Result<NativeGitRepository> create(RepositoryName name) {
                return new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS, "Created concurrently");
            }

            @Override
            public void close() {
            }
        };
        try (GitRepositories provider = new GitRepositories(backing)) {
            assertThat(provider.openBacking("bootstrap")).isSameAs(cached);
            assertThat(opens).hasValue(2);
            assertThat(provider.openBacking("bootstrap")).isSameAs(cached);
            assertThat(opens).hasValue(2);
        }
    }
}
