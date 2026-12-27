package pro.deta.orion.git.s3;

import pro.deta.orion.git.nativestorage.GitStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.test.integration.s3.MinioS3TestServer;
import pro.deta.orion.util.Result;

import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(120)
class S3NativeGitRepositoryProviderIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path directory;
    @Test
    void persistsMetadataAcrossProvidersAndOpensEmptyRepositories() throws Exception {
        try (MinioS3TestServer server = MinioS3TestServer.start("orion-s3-" + UUID.randomUUID());
             GitProjectConfiguration first = provider(server, "repos", "team/repo", "alpha");
             GitProjectConfiguration second = provider(server, "repos", "team/repo", "alpha");
             GitProjectConfiguration isolated = provider(server, "repos/nested", "team/repo")) {
            assertThat(first.registeredNames()).containsExactly("alpha", "team/repo");
            assertThat(first.exists("team/repo")).isFalse();
            assertFailure(first.find("team/repo"), Result.FailureCode.NOT_FOUND);
            NativeGitRepository created = first.create("team%2Frepo").valueOrFailure("create");
            assertThat(created.name()).isEqualTo("team/repo");
            assertThat(created.index().getHEAD()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
            assertThat(created.refs()).isEmpty();
            assertFailure(second.create("team/repo"), Result.FailureCode.FILE_ALREADY_EXISTS);
            assertThat(second.exists("team/repo")).isTrue();
            NativeGitRepository opened = second.find("team/repo").valueOrFailure("reopen");
            assertThat(opened.name()).isEqualTo("team/repo");
            assertThat(opened.index().getHEAD())
                    .isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
            first.create("alpha").valueOrFailure("create alpha");
            assertThat(second.registeredNames()).containsExactly("alpha", "team/repo");
            assertThat(isolated.registeredNames()).containsExactly("team/repo");
            assertThat(isolated.exists("team/repo")).isFalse();
            isolated.create("team/repo").valueOrFailure("isolated create");
            assertThat(isolated.registeredNames()).containsExactly("team/repo");
            assertThat(first.registeredNames()).containsExactly("alpha", "team/repo");
            first.close();
            first.close();
            assertThatThrownBy(first::registeredNames).isInstanceOf(IllegalStateException.class);
            assertThat(second.exists("alpha")).isTrue();
            try (GitProjectConfiguration reopened = provider(server, "repos/")) {
                assertThat(reopened.registeredNames()).isEmpty();
            }
        }
    }

    @Test
    void competingProvidersCreateExactlyOneRepository() throws Exception {
        try (MinioS3TestServer server = MinioS3TestServer.start("orion-s3-" + UUID.randomUUID());
             GitProjectConfiguration first = provider(server, "repos", "same");
             GitProjectConfiguration second = provider(server, "repos", "same");
             ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Result<NativeGitRepository>> one = executor.submit(() -> {
                ready.countDown();
                start.await();
                return first.create("same");
            });
            Future<Result<NativeGitRepository>> two = executor.submit(() -> {
                ready.countDown();
                start.await();
                return second.create("same");
            });
            ready.await();
            start.countDown();
            List<Result<NativeGitRepository>> results = List.of(one.get(), two.get());
            int successes = 0;
            for (Result<NativeGitRepository> result : results) {
                if (result instanceof Result.Success<NativeGitRepository> success) {
                    successes++;
                    success.value().close();
                } else {
                    assertFailure(result, Result.FailureCode.FILE_ALREADY_EXISTS);
                }
            }
            assertThat(successes).isEqualTo(1);
            assertThat(second.exists("same")).isTrue();
        }
    }

    @Test
    void missingBucketAndDeniedAccessAreFailuresNotMissingRepositories() {
        try (MinioS3TestServer server = MinioS3TestServer.start("orion-s3-" + UUID.randomUUID());
             GitProjectConfiguration missingBucket = GitProjectConfiguration.forTests(S3RepositorySource.standalone(
                     "s3://missing-" + UUID.randomUUID() + "/repos", server.endpoint(),
                     auth(server), environment(server), testRuntime.events()), "repo");
             GitProjectConfiguration denied = GitProjectConfiguration.forTests(S3RepositorySource.standalone(
                     "s3://" + server.bucketName() + "/repos", server.endpoint(), auth(server),
                     Map.of("SECRET", "wrong-secret"), testRuntime.events()), "repo")) {
            for (GitProjectConfiguration provider : List.of(missingBucket, denied)) {
                assertFailure(provider.find("repo"), Result.FailureCode.GENERAL);
                assertFailure(provider.create("repo"), Result.FailureCode.GENERAL);
                assertThatThrownBy(() -> provider.exists("repo")).isInstanceOf(UncheckedIOException.class);
                assertThat(provider.registeredNames()).containsExactly("repo");
            }
        }
    }

    @Test
    void rejectsCorruptOrMisplacedMetadata() throws Exception {
        try (MinioS3TestServer server = MinioS3TestServer.start("orion-s3-" + UUID.randomUUID());
             GitProjectConfiguration provider = provider(server, "repos", "last-page")) {
            provider.create("last-page").valueOrFailure("create");
            assertThat(provider.registeredNames()).containsExactly("last-page");
            String key = "repos/" + HexFormat.of().formatHex(GitHashAlgorithm.SHA256.newDigest()
                    .digest("last-page".getBytes(StandardCharsets.UTF_8)))
                    + "/orion-native-repository.properties";
            for (String invalid : List.of("name=other\ndefaultHead=refs/heads/main\n",
                    "name=last-page\n", "name=../bad\ndefaultHead=refs/heads/main\n", "x".repeat(8193))) {
                server.putObject(key, invalid.getBytes(StandardCharsets.UTF_8));
                try (GitProjectConfiguration fresh = provider(server, "repos", "last-page")) {
                    assertFailure(fresh.find("last-page"), Result.FailureCode.GENERAL);
                    assertThatThrownBy(() -> fresh.exists("last-page"))
                            .isInstanceOf(UncheckedIOException.class);
                    assertThat(fresh.registeredNames()).containsExactly("last-page");
                    assertFailure(fresh.create("last-page"), Result.FailureCode.FILE_ALREADY_EXISTS);
                }
            }
        }
    }

    @Test
    void xmlBindingsShareTransportAcrossBucketsAndUseUpdatedEncryptedCredentialsWithoutLocalFallback() throws Exception {
        try (MinioS3TestServer server = MinioS3TestServer.start("orion-s3-" + UUID.randomUUID());
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory);
             software.amazon.awssdk.services.s3.S3Client setup = software.amazon.awssdk.services.s3.S3Client.builder()
                     .region(software.amazon.awssdk.regions.Region.US_EAST_1)
                     .endpointOverride(java.net.URI.create(server.endpoint())).forcePathStyle(true)
                     .credentialsProvider(software.amazon.awssdk.auth.credentials.StaticCredentialsProvider.create(
                             software.amazon.awssdk.auth.credentials.AwsBasicCredentials.create(
                                     server.accessKeyId(), server.secretAccessKey()))).build()) {
            String secondBucket = "orion-s3-" + UUID.randomUUID();
            setup.createBucket(request -> request.bucket(secondBucket));
            try {
                fixture.connection(false, "archive", server.endpoint(), "us-east-1", server.accessKeyId(),
                        server.secretAccessKey(), null);
                fixture.bind("first", false, "archive", "s3://" + server.bucketName() + "/first");
                fixture.bind("second", false, "archive", "s3://" + secondBucket + "/second");
                assertThat(fixture.projects.registeredNames()).containsExactly("acme/dev/first", "acme/dev/second");
                fixture.projects.create("acme/dev/first").valueOrFailure("first bucket");
                fixture.projects.create("acme/dev/second").valueOrFailure("second bucket");
                assertThat(fixture.projects.registeredNames()).containsExactly("acme/dev/first", "acme/dev/second");
                try (S3Transport reopened = new S3Transport()) {
                    GitStorage storage = GitStorage.file(fixture.localRoot, testRuntime.events());
                    try (GitProjectConfiguration reader = GitProjectConfiguration.forTests(storage)) {
                        new GitProjectConfiguration(reader.factory(), reader.repositories(),
                                reopened, testRuntime.events(),
                                fixture.secrets).apply(fixture.current.get(), ignored -> false);
                        reader.find("acme/dev/first").valueOrFailure("reopen persisted metadata");
                    }
                }
                fixture.connection(true, "archive", server.endpoint(), "us-east-1", server.accessKeyId(),
                        "invalid-secret", null);
                fixture.bind("denied", true, "archive", "s3://" + server.bucketName() + "/denied");
                fixture.createLocal("acme/dev/denied");
                assertThatThrownBy(() -> fixture.projects.exists("acme/dev/denied"))
                        .isInstanceOf(UncheckedIOException.class);
                assertFailure(fixture.projects.find("acme/dev/denied"), Result.FailureCode.GENERAL);
                assertThat(fixture.projects.exists("acme/dev/first")).isTrue();
                fixture.connection(true, "archive", server.endpoint(), "us-east-1", server.accessKeyId(),
                        server.secretAccessKey(), null);
                assertThat(fixture.projects.exists("acme/dev/denied")).isFalse();
                fixture.projects.create("acme/dev/denied").valueOrFailure("rotated credentials");
                assertThat(fixture.projects.exists("acme/dev/denied")).isTrue();
                fixture.bind("first", false, "archive", "s3://" + server.bucketName() + "/different");
                assertThat(fixture.projects.exists("acme/dev/first")).isFalse();
                assertThat(fixture.projects.exists("acme/dev/second")).isTrue();
            } finally {
                for (var page : setup.listObjectsV2Paginator(request -> request.bucket(secondBucket))) {
                    for (var object : page.contents()) {
                        setup.deleteObject(request -> request.bucket(secondBucket).key(object.key()));
                    }
                }
                setup.deleteBucket(request -> request.bucket(secondBucket));
            }
        }
    }

    private GitProjectConfiguration provider(MinioS3TestServer server, String prefix, String... names) {
        return GitProjectConfiguration.forTests(S3RepositorySource.standalone(
                "s3://" + server.bucketName() + "/" + prefix,
                server.endpoint(), auth(server), environment(server), testRuntime.events()), names);
    }

    private static Map<String, String> auth(MinioS3TestServer server) {
        return Map.of("region", "us-east-1",
                "accessKeyId", server.accessKeyId(), "secretAccessKey", "env:SECRET");
    }

    private static Map<String, String> environment(MinioS3TestServer server) {
        return Map.of("SECRET", server.secretAccessKey());
    }

    private static void assertFailure(Result<?> result, Result.FailureCode code) {
        assertThat(result).isInstanceOf(Result.Failure.class);
        assertThat(((Result.Failure<?>) result).code()).isEqualTo(code);
    }
}
