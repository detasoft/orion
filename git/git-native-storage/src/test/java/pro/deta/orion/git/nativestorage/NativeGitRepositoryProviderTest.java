package pro.deta.orion.git.nativestorage;

import org.junit.jupiter.api.Test;
import pro.deta.orion.event.OrionEventManager;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import java.io.IOException;
import java.nio.file.Files;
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
    void directOpenCannotBypassTheStoredNameCheck(@TempDir Path root) throws IOException {
        FileRepositorySource storage = new FileRepositorySource(root, testRuntime.events());
        RepositoryName expected = RepositoryName.parse("expected");
        Path directory = storage.repositoryKey(expected);
        Path original = root.resolve("other");
        GitStorage.createLocal(original, testRuntime.events()).valueOrFailure("create").close();
        Files.move(original, directory);

        try (storage; GitRepositoryFactory factory = new GitRepositoryFactory(
                root, testRuntime.events(), Map.of())) {
            NativeGitRepository direct = factory.open("local:" + directory).valueOrFailure("open directory");
            assertThat(direct.name()).isEqualTo("other");
            assertThat(factory.open(expected.value(), storage)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> {
                        assertThat(failure.code()).isEqualTo(Result.FailureCode.GENERAL);
                        assertThat(failure.throwable()).isInstanceOf(IllegalArgumentException.class);
                    });
            assertThat(factory.open("local:" + directory).valueOrFailure("reopen")).isSameAs(direct);
        }
    }

    @Test
    void physicalDataIsAccessibleOnlyWhileRegistered(@TempDir Path directory) throws Exception {
        GitStorage storage = GitStorage.file(directory, testRuntime.events());
        GitRepositories repositories = new GitRepositories();
        try (storage; GitRepositoryFactory factory = new GitRepositoryFactory(storage, Map.of())) {
            NativeGitRepository local = factory.create(
                    RepositoryName.parse("team/repo"), storage).valueOrFailure("create");
            assertThat(repositories.registered("team/repo")).isEmpty();
            repositories.register(RepositoryName.BOOTSTRAP_CONFIG, local);
            assertThat(repositories.registeredNames()).isEmpty();
            assertThat(repositories.find("team/repo").isFailure()).isTrue();
            assertThat(storage.exists(RepositoryName.parse("other"))).isFalse();
            repositories.register("team/repo", local);
            assertThat(repositories.registeredNames()).containsExactly("team/repo");
            assertThat(repositories.find("team%2Frepo").valueOrFailure("project")).isSameAs(local);
            repositories.unregister("team/repo");
            assertThat(repositories.isRegistered("team/repo")).isFalse();
            assertThat(repositories.find("team/repo")).isInstanceOf(Result.Failure.class);
            assertThat(repositories.find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("bootstrap"))
                    .isSameAs(local);
            assertThat(storage.exists(RepositoryName.parse("team/repo"))).isTrue();
            repositories.close();
            assertThat(local.refs()).isEmpty();
            assertThat(factory.open("team/repo", storage).valueOrFailure("reopen")).isSameAs(local);
        }
    }

    @Test
    void replacingStorageBindingsPreservesAliasesAndReusesTheOriginalStorage() {
        try (GitStorage first = GitStorage.inMemory(testRuntime.events());
             GitStorage second = GitStorage.inMemory(testRuntime.events());
             GitProjectConfiguration repositories = GitProjectConfiguration.forTests(first)) {
            String name = "team/repo";
            String alias = "proxy/system/demo";
            repositories.bindForTests(Map.of(name, first));
            assertThat(repositories.isRegistered(name)).isTrue();
            assertThat(repositories.exists(name)).isFalse();
            assertThat(repositories.registeredNames()).containsExactly(name);
            NativeGitRepository original = repositories.create(name).valueOrFailure("first");
            repositories.repositories().register(alias, original);

            repositories.bindForTests(Map.of(name, second));
            assertThat(repositories.find(name).isFailure()).isTrue();
            assertThat(repositories.create(name).valueOrFailure("second")).isNotSameAs(original);
            assertThat(repositories.find("proxy%2Fsystem%2Fdemo").valueOrFailure("alias")).isSameAs(original);
            assertThat(repositories.registeredNames()).containsExactly(name);

            repositories.repositories().unregister(alias);
            repositories.bindForTests(Map.of(name, first));
            assertThat(repositories.find(alias).isFailure()).isTrue();
            assertThat(repositories.find(name).valueOrFailure("original")).isSameAs(original);
            assertThat(repositories.registeredNames()).containsExactly(name);
        }
    }

    @Test
    void retainsOneFileHandleAndFindsItAfterCreation(@TempDir Path directory) {
        try (GitStorage storage = GitStorage.file(directory, testRuntime.events());
             GitProjectConfiguration provider = GitProjectConfiguration.forTests(storage)) {
            provider.bindForTests(Map.of("team/repo", storage));
            NativeGitRepository created = provider.create("team/repo").valueOrFailure("create");
            assertThat(provider.find("team/repo").valueOrFailure("find")).isSameAs(created);
            assertThat(provider.registeredNames()).containsExactly("team/repo");
            assertThat(provider.create("team/repo")).isInstanceOf(Result.Failure.class);
        }
        try (GitStorage storage = GitStorage.file(directory, testRuntime.events());
             GitProjectConfiguration reopened = GitProjectConfiguration.forTests(storage)) {
            reopened.bindForTests(Map.of("team/repo", storage));
            assertThat(reopened.exists("team/repo")).isTrue();
            assertThat(reopened.find("team/repo").valueOrFailure("reopen").name()).isEqualTo("team/repo");
        }
    }

    @Test
    void removingStorageBindingHidesPreviouslyOpenedRepository() {
        try (GitStorage storage = GitStorage.inMemory(testRuntime.events());
             GitProjectConfiguration repositories = GitProjectConfiguration.forTests(storage)) {
            String name = "team/repo";
            repositories.bindForTests(Map.of(name, storage));
            assertThat(repositories.find(name)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            NativeGitRepository created = repositories.create(name).valueOrFailure("create");
            assertThat(repositories.repositories().registered(name)).containsSame(created);
            assertThat(repositories.exists(name)).isTrue();

            repositories.bindForTests(Map.of());

            assertThat(repositories.repositories().registered(name)).isEmpty();
            assertThat(repositories.registeredNames()).isEmpty();
            assertThat(repositories.exists(name)).isFalse();
            assertThat(repositories.find(name)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            assertThat(repositories.create(name)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_SUPPORTED));

            repositories.bindForTests(Map.of(name, storage));
            assertThat(repositories.repositories().registered(name)).containsSame(created);
        }
    }

    @Test
    void inMemorySourceDoesNotKeepASecondRepositoryRegistry() {
        GitStorage source = new InMemoryRepositorySource(testRuntime.events());
        try (GitProjectConfiguration provider = GitProjectConfiguration.forTests(source)) {
            provider.bindForTests(Map.of("team/repo", source));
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
            public OrionEventManager events() {
                return testRuntime.events();
            }

            @Override
            public boolean exists(RepositoryName name) {
                return true;
            }

            @Override
            public Result<NativeGitRepository> open(RepositoryName name) {
                return new Result.Success<>(failingHandle(name.value(), closed, handleFailure));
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
        GitRepositoryFactory factory = new GitRepositoryFactory(source, Map.of());
        factory.open("repo", source).valueOrFailure("open");
        factory.open("other", source).valueOrFailure("open other");

        assertThatThrownBy(() -> {
            try (source; factory) {
                // Close the handles before their storage.
            }
        }).isSameAs(handleFailure);
        factory.close();
        assertThat(closed.subList(0, 2)).containsExactlyInAnyOrder("repo", "other");
        assertThat(closed).hasSize(3).endsWith("source");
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
            public OrionEventManager events() {
                return testRuntime.events();
            }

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
        try (backing; GitRepositoryFactory provider =
                new GitRepositoryFactory(backing, Map.of())) {
            assertThat(provider.open("bootstrap", backing)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            assertThat(creates).hasValue(0);
            assertThat(provider.create(
                    RepositoryName.parse("bootstrap"), backing)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
            assertThat(creates).hasValue(1);
            assertThat(opens).hasValue(1);
            assertThat(provider.open("bootstrap", backing).valueOrFailure("retry")).isSameAs(cached);
            assertThat(provider.open("bootstrap", backing).valueOrFailure("cached")).isSameAs(cached);
            assertThat(opens).hasValue(2);
        }
    }
}
