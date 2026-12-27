package pro.deta.orion.git.nativestorage;

import org.junit.jupiter.api.Test;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemoryNativeGitRepositoryProviderTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void canonicalizesNamesBeforeLookupAndCollisionChecks() {
        GitRepositories provider = new GitRepositories();

        GitStorage storage = GitStorage.inMemory(testRuntime.events());
        testRuntime.own(storage);
        testRuntime.own(provider);
        provider.replaceStorageBindings(java.util.Map.of("team/repo", storage));
        NativeGitRepository created = provider.create("team%2Frepo")
                .valueOrFailure("repository");

        assertThat(created.name()).isEqualTo("team/repo");
        assertThat(provider.exists("team/repo")).isTrue();
        assertThat(provider.find("team\\repo").valueOrFailure("repository"))
                .isSameAs(created);
        assertThat(provider.create("team/repo")).isInstanceOf(Result.Failure.class);
        assertThat(provider.registeredNames()).containsExactly("team/repo");
    }

    @Test
    void rejectsBindingsDuringCleanupWhileAnotherCloseWaits() throws Exception {
        GitRepositories provider = new GitRepositories();
        CountDownLatch closing = new CountDownLatch(1);
        CompletableFuture<Void> release = new CompletableFuture<>();
        NativeGitRepository view = new NativeGitRepository("repo",
                NativeGitRepository.createInMemory(RepositoryName.parse("repo"), testRuntime.events())) {
            @Override
            public void close() {
                closing.countDown();
                release.join();
                super.close();
            }
        };
        provider.register("repo", view);
        try (ExecutorService executor = Executors.newFixedThreadPool(3)) {
            Future<?> first = executor.submit(provider::close);
            Future<?> second;
            try {
                assertThat(closing.await(5, TimeUnit.SECONDS)).isTrue();
                CountDownLatch started = new CountDownLatch(1);
                second = executor.submit(() -> {
                    started.countDown();
                    provider.close();
                });
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                executor.submit(() -> assertThatThrownBy(() -> provider.register("repo", view))
                        .isInstanceOf(IllegalStateException.class).hasMessage("Repository provider is closed"))
                        .get(5, TimeUnit.SECONDS);
                assertThatThrownBy(() -> second.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
            } finally {
                release.complete(null);
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void rejectsInvalidNamesBeforeAccessingStorage() {
        GitRepositories provider = new GitRepositories();

        assertThatThrownBy(() -> provider.exists("Repo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.find("../repo"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> provider.create("repo.git"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
