package pro.deta.orion.git.compat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.nativestorage.NativeGitRepository;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class GitCompatibilityToolTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path root;

    @Test
    void exportsANewBareRepositoryFromCommandLineArguments() throws Exception {
        Path store = root.resolve("store");
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository ignored = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            // An empty source still has a default HEAD and is a valid export.
        }
        Path output = root.resolve("demo.git");
        ByteArrayOutputStream errors = new ByteArrayOutputStream();

        int status = GitCompatibilityTool.run(new String[]{
                "export", "--store", store.toString(), "--repository", "demo", "--output", output.toString()
        }, new PrintStream(errors));

        assertThat(status).isZero();
        assertThat(Files.isRegularFile(output.resolve("HEAD"))).isTrue();
        assertThat(Files.isRegularFile(output.resolve("orion-export/object-map.tsv"))).isTrue();
        assertThat(errors.toString()).isEmpty();
    }
}
