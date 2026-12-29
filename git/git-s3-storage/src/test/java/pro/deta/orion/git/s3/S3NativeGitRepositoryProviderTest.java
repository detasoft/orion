package pro.deta.orion.git.s3;

import pro.deta.orion.bootstrap.config.location.S3Auth;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import org.junit.jupiter.api.Test;
import com.sun.net.httpserver.HttpServer;
import pro.deta.orion.util.Result;
import pro.deta.orion.git.proxy.GitRepositoryFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.exception.ApiCallTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S3NativeGitRepositoryProviderTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path directory;

    @Test
    void factorySeparatesStoragePrefixFromRepositoryNameAndReopensExistingData() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire()) {
            String url = "s3://bucket/repos#repo";
            S3Auth auth = new S3Auth("us-east-1", "test", "secret",
                    "http://127.0.0.1:" + wire.server.getAddress().getPort());
            try (GitRepositoryFactory factory = new GitRepositoryFactory(testRuntime.events())) {
                assertThatThrownBy(() -> factory.create("https://bucket/repos#repo", auth))
                        .isInstanceOf(IllegalArgumentException.class).hasMessage("Expected an S3 repository URL");
                assertThatThrownBy(() -> factory.create("s3://bucket/repos", auth))
                        .isInstanceOf(IllegalArgumentException.class);
                NativeGitRepository repo = factory.create(url, auth).valueOrFailure("create");
                assertThat(factory.open(url, auth).valueOrFailure("open")).isSameAs(repo);
                assertThat(factory.create(url, auth)).isInstanceOfSatisfying(Result.Failure.class,
                        failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
            }
            try (GitProjectConfiguration existing = provider(wire)) {
                assertThat(existing.find("repo").valueOrFailure("reopen").name())
                        .isEqualTo("repo");
            }
        }
    }

    @Test
    void createConflictLeavesRepositoryUnopenedUntilExplicitLookup() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
             GitProjectConfiguration first = provider(wire);
             GitProjectConfiguration second = provider(wire)) {
            assertThat(second.exists("repo")).isFalse();
            first.create("repo").valueOrFailure("first create");
            assertThat(second.create("repo")).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
            assertThat(second.openedNames()).isEmpty();
            second.find("repo").valueOrFailure("explicit lookup");
            assertThat(second.openedNames()).containsExactly("repo");
        }
    }

    @Test
    void freshProvidersRejectCorruptMetadataWithoutReusingAnOpenRepository() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
             GitProjectConfiguration retained = provider(wire)) {
            NativeGitRepository repository = retained.create("repo").valueOrFailure("create");
            String metadata = wire.contents.keySet().stream()
                    .filter(key -> key.endsWith("/orion-native-repository.properties")).findFirst().orElseThrow();
            for (String invalid : List.of("name=other\ndefaultHead=refs/heads/main\n", "name=repo\n",
                    "name=../bad\ndefaultHead=refs/heads/main\n", "x".repeat(8193))) {
                wire.contents.put(metadata, invalid.getBytes(StandardCharsets.UTF_8));
                assertThat(retained.find("repo").valueOrFailure("retained owner")).isSameAs(repository);
                try (GitProjectConfiguration fresh = provider(wire)) {
                    assertThat(fresh.find("repo")).isInstanceOfSatisfying(Result.Failure.class,
                            failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.GENERAL));
                    assertThatThrownBy(() -> fresh.exists("repo")).isInstanceOf(java.io.UncheckedIOException.class);
                    assertThat(fresh.names()).containsExactly("repo");
                    assertThat(fresh.create("repo")).isInstanceOfSatisfying(Result.Failure.class,
                            failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS));
                }
            }
        }
    }

    private GitProjectConfiguration provider(S3GitIndexTest.Wire wire) {
        return GitProjectConfiguration.forTests(S3RepositorySource.standalone("s3://bucket/repos",
                "http://127.0.0.1:" + wire.server.getAddress().getPort(),
                Map.of("accessKeyId", "test", "secretAccessKey", "env:SECRET"),
                Map.of("SECRET", "test"), testRuntime.events()), "repo");
    }

    @Test
    void boundsTheResponseBodyEvenWhenTheServerKeepsSendingBytes() throws Exception {
        AtomicBoolean finished = new AtomicBoolean();
        AtomicInteger bytesSent = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                exchange.sendResponseHeaders(200, 0);
                while (!finished.get()) {
                    exchange.getResponseBody().write('x');
                    exchange.getResponseBody().flush();
                    bytesSent.incrementAndGet();
                    Thread.sleep(25);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException disconnected) {
                // The SDK deadline must abort a still-active response.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try (S3Transport transport = new S3Transport();
             S3RepositorySource provider = new S3RepositorySource(
                        S3RepositorySource.parseLocation("s3://bucket/prefix"),
                        transport,
                        transport.overrides("http://127.0.0.1:" + server.getAddress().getPort(),
                                "us-east-1", true, Optional.of(StaticCredentialsProvider.create(
                                        AwsBasicCredentials.create("test", "test"))))
                                .toBuilder().apiCallTimeout(Duration.ofSeconds(2)).build(),
                        testRuntime.events())) {
            Result<?> result = provider.open(pro.deta.orion.schema.orion.v2.RepositoryName.parse("repository"));
            assertThat(result).isInstanceOf(Result.Failure.class);
            assertThat(((Result.Failure<?>) result).code()).isEqualTo(Result.FailureCode.GENERAL);
            assertThat(((Result.Failure<?>) result).throwable()).isInstanceOf(ApiCallTimeoutException.class);
            assertThat(bytesSent.get()).isGreaterThan(1);
        } finally {
            finished.set(true);
            server.stop(0);
        }
    }

    @Test
    void validatesNamesBeforeAnyRequestAndClosesIdempotently() {
        GitProjectConfiguration provider = GitProjectConfiguration.forTests(S3RepositorySource.standalone(
                "s3://bucket/", null, Map.of("accessKeyId", "test", "secretAccessKey", "env:SECRET"),
                Map.of("SECRET", "test"), testRuntime.events()));
        try (provider) {
            for (String name : List.of("../escape", "a//b", "repo.git", "/absolute", "bad%XX")) {
                assertThatThrownBy(() -> provider.create(name)).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> provider.find(name)).isInstanceOf(IllegalArgumentException.class);
                assertThatThrownBy(() -> provider.exists(name)).isInstanceOf(IllegalArgumentException.class);
            }
        }
        provider.close();
        assertThatThrownBy(() -> provider.create("valid")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.find("valid")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> provider.exists("valid")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(provider::names).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void resolvesCredentialFilesAndRejectsMissingOrInlineSecretsWithoutEchoingThem() throws Exception {
        Path secret = directory.resolve("credential");
        Files.writeString(secret, "test-secret\n");
        try (S3RepositorySource ignored = S3RepositorySource.standalone(
                "s3://bucket/prefix", null, Map.of("accessKeyId", "test",
                        "secretAccessKey", secret.toUri().toString(),
                        "sessionToken", "env:TOKEN"), Map.of("TOKEN", "test-token"), testRuntime.events())) {
            // Client construction must accept the same env/file secret conventions as S3 configuration.
        }
        for (String reference : List.of("inline-secret", "env:MISSING", "file:/does-not-exist")) {
            assertThatThrownBy(() -> S3RepositorySource.standalone("s3://bucket/prefix", null,
                    Map.of("accessKeyId", "test", "secretAccessKey", reference), Map.of(), testRuntime.events()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining(reference);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:repos", "s3://", "s3://bucket/../escape", "s3://bucket/a//b", "s3://bucket//",
            "s3://user:password@bucket/path", "s3://bucket/path?secret=value", "s3://bucket/path#fragment"})
    void rejectsInvalidLocations(String location) {
        assertThatThrownBy(
                        () ->
                                S3RepositorySource.standalone(
                                        location, null, Map.of(), Map.of(), testRuntime.events()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "http://user:password@localhost:9000", "file:/tmp/s3",
            "http://localhost:9000?key=secret", "http://localhost:9000#fragment"})
    void rejectsInvalidEndpoints(String endpoint) {
        assertThatThrownBy(() -> S3RepositorySource.standalone(
                "s3://bucket/prefix", endpoint, Map.of(), Map.of(), testRuntime.events()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("S3 endpoint");
    }

    @Test
    void rejectsIncompleteCredentialsAndInvalidOptions() {
        for (Map<String, String> auth : List.of(
                Map.of("accessKeyId", "test"), Map.of("secretAccessKey", "env:SECRET"),
                Map.of("sessionToken", "env:TOKEN"), Map.of("region", " "),
                Map.of("pathStyleAccess", "maybe"), Map.of("regoin", "eu-central-1"))) {
            assertThatThrownBy(
                            () ->
                                    S3RepositorySource.standalone(
                                            "s3://bucket/prefix",
                                            null,
                                            auth,
                                            Map.of(),
                                            testRuntime.events()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
