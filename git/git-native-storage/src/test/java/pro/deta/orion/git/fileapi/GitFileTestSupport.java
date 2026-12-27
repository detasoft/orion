package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;

import java.nio.charset.StandardCharsets;

public final class GitFileTestSupport {
    private GitFileTestSupport() {}

    public static NativeGitRepository inMemory(OrionTestRuntime runtime, String name) {
        NativeGitRepository repository = NativeGitRepository.createInMemory(
                RepositoryName.parse(name), runtime.events());
        runtime.own(repository);
        return repository;
    }

    public static void initialize(NativeGitRepository repository, String branch) throws Exception {
        GitRef ref = repository.ref(branch);
        if (ref.head().isPresent()) return;
        ObjectId tree = repository.writeObject(GitObjectType.TREE, new byte[0]);
        String content = "tree " + tree.toHex() + "\n"
                + "author Test <test@example.invalid> 1 +0000\n"
                + "committer Test <test@example.invalid> 1 +0000\n\nseed\n";
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT, content.getBytes(StandardCharsets.UTF_8));
        ref.createAt(new VcRevision.Stored(commit.toHex()));
    }
}
