package pro.deta.orion.git.s3;

import org.junit.jupiter.api.Test;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.RefSelection;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class S3GitAccessTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void closingOwnersPreventsNewAccessesButExistingAccessesCanFinish() throws Exception {
        try (S3TransportTest.Server server =
                        new S3TransportTest.Server(new CountDownLatch(0), new CountDownLatch(0));
                S3Transport transport = new S3Transport();
                S3RepositorySource source = new S3RepositorySource(
                        S3RepositorySource.parseLocation("s3://bucket/repos"), transport,
                        transport.overrides(server.endpoint(), "us-east-1", true, Optional.of(
                                StaticCredentialsProvider.create(AwsBasicCredentials.create("id", "key")))),
                        testRuntime.events());
                NativeGitRepository repository = source.create(RepositoryName.parse("repo"))
                        .valueOrFailure("create")) {
            GitIndexAccess index = repository.index().createAccess();
            GitStorageAccess storage = repository.storage().createAccess();
            repository.close();
            assertThat(index.snapshotRefs(new RefSelection.All()).refs()).isEmpty();
            index.apply();
            index.discard();
            storage.discard();
            storage.discard();
            assertThatThrownBy(repository.index()::createAccess).isInstanceOf(IOException.class);
            assertThatThrownBy(repository.storage()::createAccess).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> index.snapshotRefs(new RefSelection.All())).isInstanceOf(IOException.class);
        }
    }
}
