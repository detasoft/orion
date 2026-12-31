package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.GitHubCredentials;
import pro.deta.orion.transport.client.GitHubAppCredentials;
import pro.deta.orion.transport.client.HttpCredentials;
import pro.deta.orion.transport.client.HttpsCredentials;
import pro.deta.orion.git.client.GitClientException;
import pro.deta.orion.git.client.GitClientFailure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import javax.net.ssl.SSLContext;
import java.net.URI;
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
    void bindsTlsToHttpsAndResolvesTheTokenOnlyDuringExchange() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        HttpCredentials token = HttpCredentials.token(() -> {
            reads.incrementAndGet();
            return new char[0];
        });
        HttpsCredentials auth = new HttpsCredentials(SSLContext.getDefault(), token);
        URI uri = URI.create("https://127.0.0.1:1/repo.git");
        try (GitRepositoryFactory factory = new GitRepositoryFactory(events)) {
            assertThatThrownBy(() -> factory.create("http://127.0.0.1:1/repo.git", auth))
                    .isInstanceOf(IllegalArgumentException.class);
            GitRepository peer = factory.create(uri.toString(), auth).valueOrFailure("HTTPS");
            assertThat(reads).hasValue(0);
            assertThatThrownBy(peer::refs).isInstanceOfSatisfying(GitClientException.class, error ->
                    assertThat(error.failure().kind()).isEqualTo(GitClientFailure.Kind.AUTHENTICATION_FAILED));
            assertThat(reads).hasValue(1);
        }
        assertThatThrownBy(() -> auth.validate(uri)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> token.validate(uri)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void keepsGitHubHostRestrictionsWithCustomTls() throws Exception {
        GitHubAppCredentials app = new GitHubAppCredentials(() -> {
            throw new AssertionError("Unexpected token request");
        });
        try (GitRepositoryFactory factory = new GitRepositoryFactory(events);
             HttpsCredentials auth = new HttpsCredentials(SSLContext.getDefault(), app)) {
            assertThatThrownBy(() -> factory.create("https://github.com.example/acme/demo.git", auth))
                    .isInstanceOf(IllegalArgumentException.class);
            factory.create("https://github.com/acme/demo.git", auth).valueOrFailure("HTTPS");
        }
    }

    @Test
    void createsLocalAndGitHubRepositoriesAndClosesTheToken(@TempDir Path root) {
        GitHubCredentials auth = new GitHubCredentials("token".toCharArray());
        try (GitRepositoryFactory factory = new GitRepositoryFactory(events)) {
            String url = "local:" + root.resolve("demo");
            NativeGitRepository local = factory.create(url).valueOrFailure("create");
            assertThat(factory.open(url).valueOrFailure("open")).isSameAs(local);
            assertThatThrownBy(() -> factory.create("https://github.com.example/acme/demo.git", auth))
                    .isInstanceOf(IllegalArgumentException.class);
            GitRepository peer = factory.create("https://github.com/acme/demo.git", auth)
                    .valueOrFailure("GitHub");
            assertThat(peer).isNotNull();
            auth.validate(URI.create("https://github.com/acme/demo.git"));
        }
        assertThatThrownBy(() -> auth.validate(URI.create("https://github.com/acme/demo.git")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sharesFileProxyCacheAcrossDirectorySpellingsButNotBranches(@TempDir Path root) throws Exception {
        Path upstream = root.resolve("external repo");
        String url = "proxy://git+" + upstream.toUri();
        Files.createDirectory(upstream);
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root.resolve("cache"), events, Map.of())) {
            NativeGitRepository main = factory.createProxy(url).valueOrFailure("main");
            NativeGitRepository same = factory.createProxy(url + "/").valueOrFailure("same");
            NativeGitRepository dev = factory.createProxy(url + "?branch=dev")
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
            assertThatThrownBy(() -> factory.createProxy("proxy://git+" + root.toUri()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Cannot initialize Git repository");
        }
    }

    @Test
    void resolvesRelativePathsAgainstTheConfiguredRoot(@TempDir Path root) {
        String absolute = "local:" + root.resolve("team/app");
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, events, Map.of("TEAM", "team"))) {
            NativeGitRepository created = factory.create("local:${env:TEAM}/app")
                    .valueOrFailure("create");
            assertThat(factory.open(absolute).valueOrFailure("open")).isSameAs(created);
            assertThat(factory.open("local:team/./app").valueOrFailure("open")).isSameAs(created);
            assertThat(factory.create(absolute)).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
        }
    }

    @Test
    void reopensAnAbsolutePathWithADifferentRoot(@TempDir Path root) throws Exception {
        Path directory = root.resolve("project");
        Map<String, String> environment = Map.of("ORION_REPO_ROOT", directory.toString());
        try (GitRepositoryFactory factory = new GitRepositoryFactory(
                root.resolve("first"), events, environment)) {
            factory.create("local:${env:ORION_REPO_ROOT}")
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
            NativeGitRepository created = factory.create("LOCAL:${env:TEAM}/app")
                    .valueOrFailure("create");
            assertThat(factory.open("local:a%20b%23%2520/app").valueOrFailure("open")).isSameAs(created);
            assertThatThrownBy(() -> factory.open("local://host/app")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> factory.open("local:app?query")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectsAnUnknownEnvironmentVariable(@TempDir Path root) {
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, events, Map.of())) {
            assertThatThrownBy(() -> factory.create("local:${env:ORION_REPO_ROOT}"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Environment variable ORION_REPO_ROOT is not set");
        }
    }
}
