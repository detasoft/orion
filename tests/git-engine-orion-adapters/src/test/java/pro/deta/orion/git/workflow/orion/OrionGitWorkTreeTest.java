package pro.deta.orion.git.workflow.orion;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionGitWorkTreeTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replacesDirectoriesAndFilesInEitherStagingOrder(boolean parentFirst, @TempDir Path directory)
            throws Exception {
        String[] paths = parentFirst ? new String[]{"a", "a/b"} : new String[]{"a/b", "a"};
        Path parent = directory.resolve("a");
        Path child = parent.resolve("b");
        try (OrionGitWorkTree work = OrionGitWorkTree.create(new OrionGitClient(), directory)) {
            Files.createDirectory(parent);
            Files.writeString(child, "initial");
            work.add("a/b");
            work.commit("initial");
            String initial = work.head();

            Files.delete(child);
            Files.delete(parent);
            Files.writeString(parent, "file");
            work.add(paths);
            work.commit("replace directory");
            String file = work.head();
            assertThat(file).isNotEqualTo(initial);

            Files.delete(parent);
            Files.createDirectory(parent);
            Files.writeString(child, "final");
            work.add(paths);
            work.commit("replace file");
            assertThat(work.head()).isNotEqualTo(file);
        }
        try (NativeGitRepository repository = NativeGitRepository.openLocal(RepositoryName.parse("worktree"),
                directory.resolve(".git"), "refs/heads/main", runtime.events())) {
            byte[] content = repository.ref("main").read(files -> files.entry("a/b").readBytes());
            assertThat(content).isEqualTo("final".getBytes(StandardCharsets.UTF_8));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "40000", "160000"})
    void rejectsDeletingMissingPathsTreesAndGitlinks(String mode, @TempDir Path directory) throws Exception {
        String main = "refs/heads/main";
        ObjectId commit;
        try (NativeGitRepository repository = NativeGitRepository.openLocal(RepositoryName.parse("worktree"),
                Files.createDirectory(directory.resolve(".git")), main, runtime.events())) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            if (!mode.equals("missing")) {
                data.writeBytes((mode + " entry\0").getBytes(StandardCharsets.US_ASCII));
                data.writeBytes(repository.writeObject(GitObjectType.TREE, new byte[0]).toBytes());
            }
            ObjectId tree = repository.writeObject(GitObjectType.TREE, data.toByteArray());
            commit = repository.writeObject(GitObjectType.COMMIT,
                    ("tree " + tree + "\n\n").getBytes(StandardCharsets.US_ASCII));
            repository.updateRef(RefUpdate.fromWire(main, "0".repeat(40), commit.toHex()));
        }
        try (OrionGitWorkTree work = OrionGitWorkTree.create(new OrionGitClient(), directory)) {
            work.add("entry");
            assertThatThrownBy(() -> work.commit("delete"))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(mode.equals("missing") ? "missing: entry" : "not a file: entry");
            assertThat(work.head()).isEqualTo(commit.toHex());
        }
    }
}
