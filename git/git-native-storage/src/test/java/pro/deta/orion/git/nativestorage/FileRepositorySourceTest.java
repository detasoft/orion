package pro.deta.orion.git.nativestorage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class FileRepositorySourceTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void opensIndependentHandlesAndLeavesTheirLifecycleToTheCaller(@TempDir Path root) {
        GitRepositorySource source = new FileRepositorySource(root, testRuntime.events());
        RepositoryName name = RepositoryName.parse("team/repo");
        byte[] content = "persisted".getBytes(StandardCharsets.UTF_8);
        ObjectId blob;
        try (NativeGitRepository created = source.create(name).valueOrFailure("create")) {
            blob = created.writeObject(GitObjectType.BLOB, content);
            try (NativeGitRepository opened = source.open(name).valueOrFailure("open")) {
                assertThat(opened).isNotSameAs(created);
                source.close();
                assertThat(opened.readObject(blob)).hasValueSatisfying(object ->
                        assertThat(object.data()).isEqualTo(content));
            }
            assertThat(created.readObject(blob)).isPresent();
        }
    }

    @Test
    void missingOpenDoesNotPreventCreationAndDuplicateCreatePreservesContents(@TempDir Path root) {
        RepositoryName name = RepositoryName.parse("team/repo");
        try (GitRepositorySource source = new FileRepositorySource(root, testRuntime.events())) {
            Result<NativeGitRepository> missing = source.open(name);
            assertThat(missing).isInstanceOf(Result.Failure.class);
            assertThat(((Result.Failure<?>) missing).code()).isEqualTo(Result.FailureCode.NOT_FOUND);
            try (NativeGitRepository repository = source.create(name).valueOrFailure("create")) {
                ObjectId blob = repository.writeObject(GitObjectType.BLOB, new byte[]{1, 2, 3});
                Result<NativeGitRepository> duplicate = source.create(name);
                assertThat(duplicate).isInstanceOf(Result.Failure.class);
                assertThat(((Result.Failure<?>) duplicate).code())
                        .isEqualTo(Result.FailureCode.FILE_ALREADY_EXISTS);
                assertThat(repository.readObject(blob)).isPresent();
            }
        }
    }
}
