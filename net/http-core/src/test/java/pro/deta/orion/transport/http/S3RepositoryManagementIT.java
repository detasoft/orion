package pro.deta.orion.transport.http;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import pro.deta.orion.auth.*;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.test.integration.TestConfiguration;
import pro.deta.orion.transport.git.ConfiguredStorageManagement;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.keymaterial.*;
import pro.deta.orion.schema.orion.v2.*;
import pro.deta.orion.test.integration.s3.MinioS3TestServer;

import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(120)
class S3RepositoryManagementIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void encryptedManagementPersistsActivatesCreatesAndReopensMetadataInMinio(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        try (MinioS3TestServer server = MinioS3TestServer.start("orion-management-" + UUID.randomUUID());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     testRuntime.pkcs12Store("test-password".toCharArray()),
                     new KeyMaterialCodec(KeyMaterialOptions.pkcs12("test-password".toCharArray())),
                     testRuntime.unstartedEvents()));
             S3Transport transport = new S3Transport();
             GitStorage storage = GitStorage.file(directory, testRuntime.events());
             GitRepositoryFactory factory = new GitRepositoryFactory(storage, Map.of());
             GitRepositories repositories = new GitRepositories()) {
            OrionDocument.Organization organization = new OrionDocument.Organization(new OrganizationId("acme"), "",
                    List.of(), List.of(), List.of(), List.of(new OrionDocument.Team(new TeamId("team"), "",
                    List.of(), List.of(), List.of())), List.of(), List.of(), List.of(), List.of());
            TestConfiguration desired =
                    StorageManagementFixture.configuration(testRuntime, List.of(organization), material);
            ConfigurationSecrets secrets = new ConfigurationSecrets(
                    () -> desired.editor().current().result().valueOrFailure("Cannot read configuration document"),
                    material);
            GitProjectConfiguration projects = new GitProjectConfiguration(
                    factory, repositories, transport, testRuntime.events(), secrets);
            Runnable apply = () -> projects.apply(desired.editor().current().result()
                    .valueOrFailure("Cannot read configuration document"), name -> false);
            testRuntime.own(desired.editor().onRevision(apply));
            apply.run();
            SecurityContext actor = SecurityContext.createContext().withUserIdentity(new InternalUserImpl("root",
                    pro.deta.orion.auth.DefaultAccessControl.create("unused").grants()));
            StorageManagement management = new ConfiguredStorageManagement(
                    desired.acl(), desired.editor(), material, projects);
            assertThat(management.saveConnection(actor, Optional.empty(), "v1", true,
                    new StorageManagement.S3Input("minio", server.endpoint(), "us-east-1", true,
                            server.accessKeyId(), server.secretAccessKey().toCharArray(), null, false)))
                    .isInstanceOf(StorageManagement.Success.class);
            S3StorageBinding binding = new S3StorageBinding(new ConnectionReference(ConnectionReference.Scope.SYSTEM, "minio"),
                    URI.create("s3://" + server.bucketName() + "/management"));
            OrionAdminCreateRepositoryRoute http = new OrionAdminCreateRepositoryRoute(projects,
                    management, new com.fasterxml.jackson.databind.ObjectMapper());
            String json = "{\"name\":\"acme/team/archive\",\"connectionScope\":\"system\","
                    + "\"connection\":\"minio\",\"location\":\"" + binding.location() + "\"}";
            assertThat(http.doPost(StorageManagementFixture.request(json, actor, null)).status()).isEqualTo(201);
            assertThat(storage.exists(RepositoryName.parse("acme/team/archive"))).isFalse();
            assertThat(
                            desired
                                    .editor().current()
                                    .result().valueOrFailure("Cannot read configuration document")
                                    .organizations()
                                    .getFirst()
                                    .teams()
                                    .getFirst()
                                    .repositories()
                                    .getFirst()
                                    .storage())
                    .contains(binding);
            try (GitStorage fresh = GitStorage.file(directory, testRuntime.events());
                 GitRepositoryFactory reopened = new GitRepositoryFactory(fresh, Map.of());
                 GitRepositories restored = new GitRepositories()) {
                new GitProjectConfiguration(reopened, restored, transport, testRuntime.events(), secrets)
                        .apply(desired.editor().current().result()
                                .valueOrFailure("Cannot read configuration document"), name -> false);
                NativeGitRepository repository = restored.find("acme/team/archive").valueOrFailure("reopen");
                assertThat(repository.name()).isEqualTo("acme/team/archive");
                assertThat(repository.index().getHEAD()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
                assertThat(repository.refs()).isEmpty();
            }
            assertThat(management.createRepository(actor, "acme/team/archive", Optional.of(binding)))
                    .isEqualTo(new StorageManagement.Success<>(new StorageManagement.Created(false)));
        }
    }
}
