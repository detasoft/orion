package pro.deta.orion.git.s3;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.util.OrionUtils;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.util.VcChangeDescription;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class ConfiguredS3StorageTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path directory;

    @Test
    void closesWhenRegisteringProjectsDuringTransportShutdown() throws Exception {
        S3Transport transport = new S3Transport();
        GitStorage storage = GitStorage.inMemory(testRuntime.events());
        GitRepositories repositories = new GitRepositories();
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl()),
                List.of());
        ConfigurationSecrets secrets = new ConfigurationSecrets(() -> document, new OrionKeyMaterial());
        CompletableFuture<Void> entered = new CompletableFuture<>();
        CompletableFuture<Void> activate = new CompletableFuture<>();
        FutureTask<Void> operation = new FutureTask<>(() -> transport.operation(() -> {
            entered.complete(null);
            activate.join();
            try (GitRepositoryFactory factory = new GitRepositoryFactory(storage, java.util.Map.of())) {
                new GitProjectConfiguration(factory, repositories, transport, testRuntime.events(), secrets)
                        .apply(document, ignored -> false);
            }
            return null;
        }));
        FutureTask<Void> close = new FutureTask<>(transport::close, null);
        Thread.ofPlatform().daemon().start(operation);
        try {
            entered.get(5, TimeUnit.SECONDS);
            Thread closing = Thread.ofPlatform().daemon().start(close);
            assertThat(OrionUtils.waitForCondition(() -> closing.getState() == Thread.State.WAITING)).isTrue();
        } finally {
            activate.complete(null);
        }
        operation.get(5, TimeUnit.SECONDS);
        close.get(5, TimeUnit.SECONDS);
        repositories.close();
        storage.close();
        assertThatThrownBy(() -> transport.operation(() -> null)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void retainsLocalBootstrapWithoutReadingItsOwnConfiguration() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            NativeGitRepository local = fixture.projects.factory().create(
                    RepositoryName.parse("orion"), fixture.storage)
                    .valueOrFailure("create local bootstrap");
            GitFile file = local.ref("main").file("orion.xml");
            byte[] content = {1, 2};
            CommitId revision = file.write(null, content, new VcChangeDescription(VcChangeAuthor.EMPTY, "init"));
            String endpoint = "http://127.0.0.1:" + wire.server.getAddress().getPort();
            fixture.connection(true, "archive", endpoint, "us-east-1", "id", "key", null);
            fixture.bind("repo", true, "archive", "s3://bucket/prefix");
            assertThat(fixture.projects.registeredNames()).containsExactly("acme/dev/repo");
            assertThat(fixture.projects.find("orion").isFailure()).isTrue();
            assertThat(file.events()).isSameAs(local.events());
            assertThat(file.revision()).contains(revision);
            assertThat(file.read(revision)).isEqualTo(content);
            assertThat(fixture.projects.exists("acme/dev/missing")).isFalse();
        }
    }

    @Test
    void reopensRepositoryFromSerializedBindingsAndEncryptedCredentials() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            String endpoint = "http://127.0.0.1:" + wire.server.getAddress().getPort();
            fixture.connection(true, "archive", endpoint, "us-east-1", "id", "key", null);
            fixture.bind("repo", true, "archive", "s3://bucket/prefix");
            NativeGitRepository created = fixture.projects.create("acme/dev/repo").valueOrFailure("create");
            ByteArrayOutputStream xml = new ByteArrayOutputStream();
            OrionDocumentCodec.write(fixture.current.get(), xml);
            OrionDocument persisted = OrionDocumentCodec.read(new ByteArrayInputStream(xml.toByteArray()));
            GitStorage storage = GitStorage.file(fixture.localRoot, testRuntime.events());
            try (S3Transport transport = new S3Transport(); storage;
                 GitRepositoryFactory factory = new GitRepositoryFactory(storage, java.util.Map.of());
                 GitRepositories repositories = new GitRepositories()) {
                wire.authorizations.clear();
                new GitProjectConfiguration(factory, repositories, transport, testRuntime.events(),
                        new ConfigurationSecrets(() -> persisted, fixture.material)).apply(persisted, ignored -> false);
                assertThat(wire.authorizations).isNotEmpty();
                int requests = wire.authorizations.size();
                NativeGitRepository repository = repositories.find("acme/dev/repo").valueOrFailure("reopen");
                assertThat(wire.authorizations).hasSize(requests);
                assertThat(repository).isNotSameAs(created);
                assertThat(repository.name()).isEqualTo("acme/dev/repo");
                assertThat(repository.index().getHEAD()).isEqualTo(created.index().getHEAD());
                assertThat(repository.refs()).isEmpty();
            }
            assertThat(fixture.storage.exists(RepositoryName.parse("acme/dev/repo"))).isFalse();
        }
    }
    @Test
    void replacesRotatedCredentialsAndRetainsTheIndexAtAnUnchangedAddress() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            String endpoint = "http://127.0.0.1:" + wire.server.getAddress().getPort();
            fixture.connection(true, "archive", endpoint, "us-east-1", "old-id", "old-key", null);
            fixture.bind("repo", true, "archive", "s3://bucket/prefix");
            NativeGitRepository first = fixture.projects.create("acme/dev/repo").valueOrFailure("create");
            fixture.connection(true, "archive", endpoint, "eu-west-1", "new-id", "new-key", "new-token");
            NativeGitRepository rotated = fixture.projects.find("acme/dev/repo").valueOrFailure("rotate");
            assertThat(rotated).isNotSameAs(first);
            GitIndexAccess reader = rotated.index().createAccess();
            PackId pack = PackId.create();
            GitIndexAccess writer = rotated.index().createAccess(Optional.of(pack));
            try (AutoCloseable completion = () -> { reader.discard(); writer.discard(); }) {
                assertThat(reader.packs()).isEmpty();
                IndexedObject object = new IndexedObject(pack, new ObjectId("a".repeat(40)),
                        GitObjectType.BLOB, 1, 0, 4, Optional.empty());
                writer.addObject(object);
                fixture.bind("repo", true, "archive", "s3://bucket/prefix/");
                NativeGitRepository next = fixture.projects.find("acme%2Fdev%2Frepo").valueOrFailure("find");
                assertThat(next).isSameAs(rotated);
                assertThat(next.index().withAccess(access -> access.packs()).isEmpty()).isTrue();
                writer.publishIndex(new PackMetadata(pack, new PackChecksum("b".repeat(40)),
                        pack.toString(), 1, 40));
                assertThat(wire.authorizations.getLast()).contains("Credential=new-id/", "/eu-west-1/s3/");
                assertThat(reader.locations(object.objectId())).containsExactly(object);
                List<IndexedObject> locations = next.index().withAccess(
                        access -> access.locations(object.objectId()));
                assertThat(locations).containsExactly(object);
                assertThat(wire.indexLists).hasValue(1);
                assertThat(wire.indexGets).hasValue(0);
                PackId laterPack = PackId.create();
                GitIndexAccess laterWriter = rotated.index().createAccess(Optional.of(laterPack));
                fixture.bind("repo", true, "archive", "s3://bucket/other");
                NativeGitRepository other = fixture.projects.create("acme/dev/repo").valueOrFailure("other");
                assertThat(other).isNotSameAs(rotated);
                IndexedObject later = new IndexedObject(laterPack, new ObjectId("c".repeat(40)),
                        GitObjectType.BLOB, 1, 0, 4, Optional.empty());
                try (AutoCloseable laterCompletion = laterWriter::discard) {
                    laterWriter.addObject(later);
                    fixture.bind("repo", true, "archive", "s3://bucket/prefix");
                    GitRepositories repositories = fixture.projects.repositories();
                    NativeGitRepository returned = repositories.find("acme/dev/repo").valueOrFailure("return");
                    assertThat(returned).isSameAs(rotated);
                    assertThat(returned.index().withAccess(a -> a.locations(later.objectId())).isEmpty()).isTrue();
                    laterWriter.publishIndex(new PackMetadata(laterPack, new PackChecksum("d".repeat(40)),
                            laterPack.toString(), 1, 40));
                    List<IndexedObject> published = returned.index().withAccess(a -> a.locations(later.objectId()));
                    assertThat(published).containsExactly(later);
                }
                assertThat(reader.locations(object.objectId())).containsExactly(object);
                assertThat(other.index().withAccess(access -> access.packs()).isEmpty()).isTrue();
                fixture.projects.close();
                assertThatThrownBy(other.index()::createAccess).isInstanceOf(IOException.class);
                assertThatThrownBy(rotated.index()::createAccess).isInstanceOf(IOException.class);
            }
        }
    }

    @Test
    void rotatingOnlyTheSecretReplacesTheRepositoryWithoutARefreshOnUnrelatedChanges() throws Exception {
        try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            String endpoint = "http://127.0.0.1:" + wire.server.getAddress().getPort();
            fixture.connection(true, "archive", endpoint, "us-east-1", "id", "old-key", null);
            fixture.bind("repo", true, "archive", "s3://bucket/prefix");
            NativeGitRepository original = fixture.projects.create("acme/dev/repo").valueOrFailure("create");
            fixture.bind("pending", true, "archive", "s3://bucket/prefix");
            wire.authorizations.clear();
            fixture.apply(fixture.current.get().replaceAccessControl(new AccessControl()));
            assertThat(fixture.projects.find("acme/dev/repo").valueOrFailure("unchanged")).isSameAs(original);
            assertThat(wire.authorizations.size()).isZero();
            assertThat(fixture.projects.find("acme/dev/pending")).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            assertThat(wire.authorizations).isNotEmpty();
            fixture.connection(true, "archive", endpoint, "us-east-1", "id", "new-key", null);
            assertThat(fixture.projects.find("acme/dev/repo").valueOrFailure("rotate")).isNotSameAs(original);
        }
    }

    @Test
    void removingABindingStopsRoutingAndReaddingItReusesTheOwner() throws Exception {
        for (boolean listing : List.of(false, true)) {
            try (S3GitIndexTest.Wire wire = new S3GitIndexTest.Wire();
                 S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
                String endpoint = "http://127.0.0.1:" + wire.server.getAddress().getPort();
                fixture.connection(true, "archive", endpoint, "us-east-1", "id", "key", null);
                fixture.bind("repo", true, "archive", "s3://bucket/prefix");
                NativeGitRepository repository = fixture.projects.create("acme/dev/repo").valueOrFailure("create");
                OrionDocument bound = fixture.current.get();
                fixture.apply(new OrionDocument(bound.system(), List.of()));
                if (listing) assertThat(fixture.projects.registeredNames()).isEmpty();
                else assertThat(fixture.projects.exists("acme/dev/repo")).isFalse();
                assertThat(fixture.projects.find("acme/dev/repo").isFailure()).isTrue();
                fixture.apply(bound);
                assertThat(fixture.projects.find("acme/dev/repo").valueOrFailure("readd binding"))
                        .isSameAs(repository);
            }
        }
    }

    @Test
    void changedEndpointRegionAndEncryptedCredentialsApplyOnlyToSubsequentOperations() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (S3TransportTest.Server old = new S3TransportTest.Server(entered, release, 1);
             S3TransportTest.Server next = new S3TransportTest.Server(new CountDownLatch(0), new CountDownLatch(0));
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory);
             ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture.connection(true, "archive", old.endpoint(), "eu-west-1", "old-id", "old-key", "old-token");
            fixture.bind("repo", true, "archive", "s3://bucket/prefix");
            Future<Boolean> inFlight = executor.submit(() -> fixture.projects.exists("acme/dev/repo"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                fixture.connection(true, "archive", next.endpoint(), "ap-south-1", "new-id", "new-key", "new-token");
                assertThat(fixture.projects.exists("acme/dev/repo")).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(inFlight.get()).isFalse();
            assertThat(old.requests.getLast().authorization()).contains("Credential=old-id/", "/eu-west-1/s3/");
            assertThat(old.requests.getLast().token()).isEqualTo("old-token");
            assertThat(next.requests.getFirst().authorization()).contains("Credential=new-id/", "/ap-south-1/s3/");
            assertThat(next.requests.getFirst().token()).isEqualTo("new-token");
        }
    }

    @Test
    void explicitScopeSurvivesEncryptedSecretAndAclEditsAndS3AbsenceSuppressesLocalData() throws Exception {
        try (S3TransportTest.Server server = new S3TransportTest.Server(new CountDownLatch(0), new CountDownLatch(0));
             S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            fixture.connection(true, "archive", server.endpoint(), "us-east-1", "system-id", "system-key", null);
            fixture.connection(false, "archive", server.endpoint(), "us-east-1", "organization-id", "org-key", null);
            fixture.bind("system", true, "archive", "s3://bucket/system");
            fixture.bind("organization", false, "archive", "s3://bucket/organization");
            fixture.connection(false, "archive", server.endpoint(), "eu-west-1", "organization-id", "changed-key", null);
            fixture.apply(fixture.current.get().replaceAccessControl(new AccessControl()));
            ByteArrayOutputStream xml = new ByteArrayOutputStream();
            OrionDocumentCodec.write(fixture.current.get(), xml);
            assertThat(xml.toString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("system-key", "changed-key");
            fixture.apply(OrionDocumentCodec.read(new ByteArrayInputStream(xml.toByteArray())));
            fixture.createLocal("acme/dev/system");
            fixture.bind("local", true, null, null);
            fixture.projects.create("acme/dev/local").valueOrFailure("local data");
            server.requests.clear();
            assertThat(fixture.projects.exists("acme%2Fdev%2Fsystem")).isFalse();
            assertThat(fixture.projects.exists("acme/dev/organization")).isFalse();
            assertThat(server.requests.get(0).authorization()).contains("Credential=system-id/");
            assertThat(server.requests.get(1).authorization()).contains("Credential=organization-id/", "/eu-west-1/s3/");
            assertThat(fixture.projects.registeredNames()).containsExactly(
                    "acme/dev/local", "acme/dev/organization", "acme/dev/system");
            assertThat(fixture.projects.find("acme/dev/system").isFailure()).isTrue();
        }
    }

    @Test
    void unrelatedConnectionCredentialsDoNotBlockUnboundLocalRepositories() throws Exception {
        try (S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            fixture.connection(true, "unavailable", "http://127.0.0.1:1", "us-east-1", "id", "key", null);
            fixture.bind("remote", true, "unavailable", "s3://bucket/prefix");
            fixture.bind("local", true, null, null);
            fixture.createLocal("acme/dev/local");
            ConfigurationSecrets unavailable = new ConfigurationSecrets(fixture.current::get,
                    new OrionKeyMaterial());
            GitProjectConfiguration projects = new GitProjectConfiguration(fixture.projects.factory(),
                    fixture.projects.repositories(), fixture.transport, testRuntime.events(), unavailable);
            projects.apply(fixture.current.get(), ignored -> false);
            assertThat(projects.exists("acme/dev/local")).isTrue();
            projects.find("acme/dev/local").valueOrFailure("local read");
            assertThatThrownBy(() -> projects.exists("acme/dev/remote"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(projects.find("acme/dev/remote").isFailure()).isTrue();
            assertThat(projects.create("acme/dev/remote").isFailure()).isTrue();
            assertThat(projects.exists("acme/dev/local")).isTrue();
        }
    }

    @Test
    void bootstrapBindingsAreRejectedBeforeRuntimeActivation() throws Exception {
        try (S3ConfigurationFixture fixture = new S3ConfigurationFixture(directory)) {
            fixture.connection(true, "archive", "http://127.0.0.1:1", "us-east-1", "id", "key", null);
            fixture.bind("config", true, "archive", "s3://bucket/config");
            assertThatThrownBy(() -> fixture.projects.apply(fixture.current.get(),
                    "acme/dev/config"::equals)).hasMessageContaining("must use the default storage");
        }
    }
}
