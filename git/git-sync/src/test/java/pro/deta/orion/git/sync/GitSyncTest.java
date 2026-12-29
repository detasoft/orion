package pro.deta.orion.git.sync;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.VcChangeDescription;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pro.deta.orion.git.sync.GitBranchAction.*;

class GitSyncTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    @Test
    void followsSymbolicHeadInBothDirectionsAndPreservesDivergence() throws Exception {
        try (NativeGitRepository local = repository("local"); NativeGitRepository remote = repository("remote")) {
            GitSync sync = new GitSync(local, remote);
            RefId branch = new RefId("refs/heads/topic");
            local.setHead(new Head.Symbolic(branch));
            write(local, "draft", null, 0);
            CommitId unrelated = write(remote, "other", null, 1);
            assertThat(sync.sync()).isEqualTo(NO_OP);
            CommitId first = write(remote, "topic", null, 2);
            assertThat(sync.sync()).isEqualTo(CREATE_LOCAL);
            assertThat(local.readObject(unrelated)).isEmpty();
            CommitId second = write(local, "topic", first, 3);
            assertThat(sync.sync()).isEqualTo(PUSH_UPSTREAM);
            assertThat(remote.refs()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    branch.value(), second.toHex(), "refs/heads/other", unrelated.toHex()));
            assertThat(sync.sync()).isEqualTo(NO_OP);
            CommitId third = write(remote, "topic", second, 4);
            assertThat(sync.sync()).isEqualTo(FAST_FORWARD_LOCAL);
            CommitId left = write(local, "topic", third, 5);
            CommitId right = write(remote, "topic", third, 6);
            assertThat(sync.sync()).isEqualTo(DIVERGED);
            assertThat(local.refs()).hasSize(2).containsEntry(branch.value(), left.toHex());
            assertThat(remote.refs()).containsEntry(branch.value(), right.toHex());
        }
    }

    @Test
    void detachedHeadRequiresAnExplicitBranchForInitialPush() throws Exception {
        try (NativeGitRepository local = repository("local"); NativeGitRepository remote = repository("remote")) {
            CommitId first = write(local, "main", null, 1);
            local.setHead(new Head.Detached(first));
            GitSync sync = new GitSync(local, remote);
            assertThatThrownBy(sync::sync).isInstanceOf(GitOperationException.class).hasMessageContaining("Detached");
            assertThatThrownBy(() -> sync.sync(new RefId("refs/tags/v1")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(remote.refs()).isEmpty();
            assertThat(sync.sync(new RefId("refs/heads/main"))).isEqualTo(PUSH_UPSTREAM);
            assertThat(remote.refs()).containsExactlyEntriesOf(Map.of("refs/heads/main", first.toHex()));
        }
    }

    @Test
    void refusesToPublishANonCommitAsANewBranch() throws Exception {
        try (NativeGitRepository local = repository("local"); NativeGitRepository remote = repository("remote")) {
            ObjectId blob = local.writeObject(GitObjectType.BLOB, new byte[]{1});
            local.updateRef(new RefUpdate(new RefId("refs/heads/main"), Optional.empty(), Optional.of(blob)));
            assertThatThrownBy(() -> new GitSync(local, remote).sync())
                    .isInstanceOf(GitOperationException.class).hasMessageContaining("does not point to a commit");
            assertThat(remote.refs()).isEmpty();
        }
    }

    @Test
    void rejectsConcurrentRemoteCreationInsteadOfPushingOverIt() throws Exception {
        try (NativeGitRepository local = repository("local"); NativeGitRepository remote = repository("remote")) {
            write(local, "main", null, 1);
            NativeGitRepository racing = new NativeGitRepository("racing", remote) {
                @Override
                public void fetch(Fetch selection) throws IOException {
                    remote.fetch(selection);
                    write(remote, "main", null, 2);
                }

                @Override
                public PushResult push(UpdateSelection selection, boolean atomic, PackSource source)
                        throws IOException {
                    return remote.push(selection, atomic, source);
                }
            };
            assertThatThrownBy(() -> new GitSync(local, racing).sync())
                    .isInstanceOf(GitOperationException.class).hasMessageContaining("Push rejected");
            assertThat(remote.refs()).isNotEqualTo(local.refs());
        }
    }

    private NativeGitRepository repository(String name) {
        return NativeGitRepository.createInMemory(RepositoryName.parse(name), runtime.events());
    }

    private static CommitId write(NativeGitRepository repo, String branch, CommitId old, int value)
            throws IOException {
        return repo.ref(branch).file("data").write(old, new byte[]{(byte) value}, VcChangeDescription.EMPTY);
    }
}
