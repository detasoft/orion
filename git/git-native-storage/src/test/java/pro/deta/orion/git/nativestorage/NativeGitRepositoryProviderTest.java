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
        try (storage; GitRepositories repositories = new GitRepositories()) {
            NativeGitRepository local = repositories.create("team/repo", storage).valueOrFailure("create");
            repositories.register(RepositoryName.BOOTSTRAP_CONFIG, local);
            assertThat(repositories.registeredNames()).isEmpty();
            assertThat(repositories.find("team/repo").isFailure()).isTrue();
            assertThat(repositories.create("other").isFailure()).isTrue();
            assertThat(storage.exists(RepositoryName.parse("other"))).isFalse();
            repositories.replaceStorageBindings(Map.of("team/repo", storage));
            assertThat(repositories.registeredNames()).containsExactly("team/repo");
            assertThat(repositories.find("team%2Frepo").valueOrFailure("project")).isSameAs(local);
            repositories.replaceStorageBindings(Map.of());
            assertThat(repositories.exists("team/repo")).isFalse();
            assertThat(repositories.find("team/repo")).isInstanceOf(Result.Failure.class);
            assertThat(repositories.find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("bootstrap"))
                    .isSameAs(local);
            assertThat(storage.exists(RepositoryName.parse("team/repo"))).isTrue();
        }
    }

    @Test
    void replacingStorageBindingsPreservesAliasesAndReusesTheOriginalStorage() {
        try (GitStorage first = GitStorage.inMemory(testRuntime.events());
             GitStorage second = GitStorage.inMemory(testRuntime.events());
             GitRepositories repositories = new GitRepositories()) {
            String name = "team/repo";
            String alias = "proxy/system/demo";
            repositories.replaceStorageBindings(Map.of(name, first));
            assertThat(repositories.isRegistered(name)).isTrue();
            assertThat(repositories.exists(name)).isFalse();
            assertThat(repositories.registeredNames()).containsExactly(name);
            NativeGitRepository original = repositories.create(name).valueOrFailure("first");
            repositories.register(alias, original);

            repositories.replaceStorageBindings(Map.of(name, second));
            assertThat(repositories.find(name).isFailure()).isTrue();
            assertThat(repositories.create(name).valueOrFailure("second")).isNotSameAs(original);
            assertThat(repositories.find("proxy%2Fsystem%2Fdemo").valueOrFailure("alias")).isSameAs(original);
            assertThat(repositories.registeredNames()).containsExactly(name);

            repositories.unregister(alias);
            repositories.replaceStorageBindings(Map.of(name, first));
            assertThat(repositories.find(alias).isFailure()).isTrue();
            assertThat(repositories.find(name).valueOrFailure("original")).isSameAs(original);
            assertThat(repositories.registeredNames()).containsExactly(name);
        }
    }

    @Test
    void retainsOneFileHandleAndFindsItAfterCreation(@TempDir Path directory) {
        try (GitStorage storage = GitStorage.file(directory, testRuntime.events());
             GitRepositories provider = new GitRepositories()) {
            provider.replaceStorageBindings(Map.of("team/repo", storage));
            NativeGitRepository created = provider.create("team/repo").valueOrFailure("create");
            assertThat(provider.find("team/repo").valueOrFailure("find")).isSameAs(created);
            assertThat(provider.registeredNames()).containsExactly("team/repo");
            assertThat(provider.create("team/repo")).isInstanceOf(Result.Failure.class);
        }
        try (GitStorage storage = GitStorage.file(directory, testRuntime.events());
             GitRepositories reopened = new GitRepositories()) {
            reopened.replaceStorageBindings(Map.of("team/repo", storage));
            assertThat(reopened.exists("team/repo")).isTrue();
            assertThat(reopened.find("team/repo").valueOrFailure("reopen").name()).isEqualTo("team/repo");
        }
    }

    @Test
    void removingStorageBindingHidesPreviouslyOpenedRepository() {
        try (GitStorage storage = GitStorage.inMemory(testRuntime.events());
             GitRepositories repositories = new GitRepositories()) {
            String name = "team/repo";
            repositories.replaceStorageBindings(Map.of(name, storage));
            assertThat(repositories.find(name)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            NativeGitRepository created = repositories.create(name).valueOrFailure("create");
            assertThat(repositories.exists(name)).isTrue();

            repositories.replaceStorageBindings(Map.of());

            assertThat(repositories.registeredNames()).isEmpty();
            assertThat(repositories.exists(name)).isFalse();
            assertThat(repositories.find(name)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            assertThat(repositories.create(name)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_SUPPORTED));

            repositories.replaceStorageBindings(Map.of(name, storage));
            assertThat(repositories.find(name).valueOrFailure("reopen")).isSameAs(created);
        }
    }

    @Test
    void inMemorySourceDoesNotKeepASecondRepositoryRegistry() {
        GitStorage source = new InMemoryRepositorySource(testRuntime.events());
        try (source; GitRepositories provider = new GitRepositories()) {
            provider.replaceStorageBindings(Map.of("team/repo", source));
            assertThat(provider.find("team/repo")).isInstanceOf(Result.Failure.class);
            NativeGitRepository created = provider.create("team/repo").valueOrFailure("create");
            assertThat(source.exists(RepositoryName.parse("team/repo"))).isFalse();
            assertThat(provider.find("team/repo").valueOrFailure("find")).isSameAs(created);
            assertThat(provider.registeredNames()).containsExactly("team/repo");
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
        GitRepositories provider = new GitRepositories();
        provider.open("repo", source).valueOrFailure("open");
        provider.register("repo", failingHandle("view", closed, handleFailure));

        assertThatThrownBy(() -> {
            try (source; provider) {
                // Close the handles before their storage.
            }
        }).isSameAs(handleFailure);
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
    void openingAndCreatingAreSeparateWhenAnotherOwnerWinsTheRace() {
        AtomicInteger opens = new AtomicInteger();
        AtomicInteger creates = new AtomicInteger();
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
                creates.incrementAndGet();
                return new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS, "Created concurrently");
            }

            @Override
            public void close() {
            }
        };
        try (backing; GitRepositories provider = new GitRepositories()) {
            assertThat(provider.open("bootstrap", backing)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            assertThat(creates).hasValue(0);
            assertThat(provider.create("bootstrap", backing)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
            assertThat(creates).hasValue(1);
            assertThat(opens).hasValue(1);
            assertThat(provider.open("bootstrap", backing).valueOrFailure("retry")).isSameAs(cached);
            assertThat(provider.open("bootstrap", backing).valueOrFailure("cached")).isSameAs(cached);
            assertThat(opens).hasValue(2);
        }
    }
}
