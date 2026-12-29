package pro.deta.orion.git.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.client.GitHubGitCredentials;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitRepositoryFactoryTest {
    private final OrionEventManager events = new OrionEventManager();

    @Test
    void createsLocalAndGitHubRepositoriesAndClosesTheToken(@TempDir Path root) {
        GitHubGitCredentials auth = new GitHubGitCredentials("token".toCharArray());
        try (GitRepositoryFactory factory = new GitRepositoryFactory(events)) {
            String url = "local:" + root.resolve("demo");
            NativeGitRepository local = factory.create(url).valueOrFailure("create");
            assertThat(factory.open(url).valueOrFailure("open")).isSameAs(local);
            assertThatThrownBy(() -> factory.create("https://github.com.example/acme/demo.git", auth))
                    .isInstanceOf(IllegalArgumentException.class);
            GitRepository peer = factory.create("https://github.com/acme/demo.git", auth)
                    .valueOrFailure("GitHub");
            assertThat(peer).isNotNull();
            assertThat(auth.copyCharacters()).containsExactly("token".toCharArray());
        }
        assertThatThrownBy(auth::copyCharacters).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sharesFileProxyCacheAcrossDirectorySpellingsButNotBranches(@TempDir Path root) throws Exception {
        Path upstream = root.resolve("external repo");
        String url = "proxy://git+" + upstream.toUri();
        Files.createDirectory(upstream);
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root.resolve("cache"), events, Map.of())) {
            NativeGitRepository main = factory.create(url, GitAuthorizer.none()).valueOrFailure("main");
            NativeGitRepository same = factory.create(url + "/", GitAuthorizer.none()).valueOrFailure("same");
            NativeGitRepository dev = factory.create(url + "?branch=dev", GitAuthorizer.none())
                    .valueOrFailure("dev");
            assertThat(same.eventSource()).isSameAs(main.eventSource());
            assertThat(dev.eventSource()).isNotSameAs(main.eventSource());
            assertThat(upstream).isEmptyDirectory();
        }
    }

    @Test
    void reportsACacheCreatedConcurrentlyAsAConflict(@TempDir Path root) {
        GitStorage memory = GitStorage.inMemory(events);
        AtomicInteger opens = new AtomicInteger();
        AtomicReference<Result<NativeGitRepository>> createdByOther = new AtomicReference<>();
        GitStorage racing = new GitStorage() {
            public OrionEventManager events() { return events; }
            public boolean exists(RepositoryName name) { return false; }
            public Result<NativeGitRepository> open(RepositoryName name) {
                return opens.getAndIncrement() == 0
                        ? new Result.Failure<>(Result.FailureCode.NOT_FOUND, "missing") : createdByOther.get();
            }
            public Result<NativeGitRepository> create(RepositoryName name) {
                createdByOther.set(memory.create(name));
                return new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS, "created concurrently");
            }
            public void close() { }
        };
        try (GitRepositoryFactory factory = new GitRepositoryFactory(racing, Map.of())) {
            assertThatThrownBy(() -> factory.create("proxy://git+" + root.toUri(), GitAuthorizer.none()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Cannot initialize Git repository");
        }
    }

    @Test
    void resolvesRelativePathsAgainstTheConfiguredRoot(@TempDir Path root) {
        String absolute = "local:" + root.resolve("team/app");
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, events, Map.of("TEAM", "team"))) {
            NativeGitRepository created = factory.create("local:${env:TEAM}/app", GitAuthorizer.none())
                    .valueOrFailure("create");
            assertThat(factory.open(absolute).valueOrFailure("open")).isSameAs(created);
            assertThat(factory.open("local:team/./app").valueOrFailure("open")).isSameAs(created);
            assertThat(factory.create(absolute, GitAuthorizer.none())).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
        }
    }

    @Test
    void reopensAnAbsolutePathWithADifferentRoot(@TempDir Path root) throws Exception {
        Path directory = root.resolve("project");
        Map<String, String> environment = Map.of("ORION_REPO_ROOT", directory.toString());
        try (GitRepositoryFactory factory = new GitRepositoryFactory(
                root.resolve("first"), events, environment)) {
            factory.create("local:${env:ORION_REPO_ROOT}", GitAuthorizer.none())
                    .valueOrFailure("create");
        }
        try (GitRepositoryFactory factory = new GitRepositoryFactory(
                root.resolve("second"), events, Map.of())) {
            NativeGitRepository reopened = factory.open("local:" + directory).valueOrFailure("reopen");
            assertThat(reopened.name()).isEqualTo("project");
            assertThat(reopened.refs()).isEmpty();
            assertThat(reopened.head()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
        }
    }

    @Test
    void decodesLocalUrisAndKeepsEnvironmentValuesLiteral(@TempDir Path root) {
        Map<String, String> environment = Map.of("TEAM", "a b#%20");
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, events, environment)) {
            NativeGitRepository created = factory.create("LOCAL:${env:TEAM}/app", GitAuthorizer.none())
                    .valueOrFailure("create");
            assertThat(factory.open("local:a%20b%23%2520/app").valueOrFailure("open")).isSameAs(created);
            assertThatThrownBy(() -> factory.open("local://host/app")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> factory.open("local:app?query")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsAnUnknownEnvironmentVariable(@TempDir Path root) {
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, events, Map.of())) {
            assertThatThrownBy(() -> factory.create("local:${env:ORION_REPO_ROOT}", GitAuthorizer.none()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Environment variable ORION_REPO_ROOT is not set");
        }
    }
}
