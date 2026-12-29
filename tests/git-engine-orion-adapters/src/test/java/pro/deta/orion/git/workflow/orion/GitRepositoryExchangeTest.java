package pro.deta.orion.git.workflow.orion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.git.proxy.GitAuthorizer;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.VcChangeDescription;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitRepositoryExchangeTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    enum Peer { LOCAL, PROXY, CLIENT }

    @Test
    void pullsOneBranchRepeatedlyWithoutOverwritingLocalHistory(@TempDir Path root) throws Exception {
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), Map.of())) {
            NativeGitRepository peer = factory.create("local:origin", GitAuthorizer.none())
                    .valueOrFailure("peer");
            NativeGitRepository repo = factory.create("local:copy", GitAuthorizer.none())
                    .valueOrFailure("copy");
            RefId source = new RefId("refs/heads/topic");
            RefId main = new RefId("refs/heads/main");
            assertThatThrownBy(() -> repo.pull(peer, source, main)).isInstanceOf(GitOperationException.class);

            GitFile upstream = peer.ref("topic").file("data");
            GitFile copy = repo.ref("main").file("data");
            CommitId first = upstream.write(null, new byte[]{1}, VcChangeDescription.EMPTY);
            assertThat(repo.pull(peer, source, main)).isEqualTo(first);
            assertThat(repo.pull(peer, source, main)).isEqualTo(first);
            CommitId next = upstream.write(first, new byte[]{2}, VcChangeDescription.EMPTY);
            assertThat(repo.pull(peer, source, main)).isEqualTo(next);
            assertThat(copy.read(next)).containsExactly(2);

            CommitId local = copy.write(next, new byte[]{3}, VcChangeDescription.EMPTY);
            assertThatThrownBy(() -> repo.pull(peer, source, main)).isInstanceOf(GitOperationException.class);
            CommitId remote = upstream.write(next, new byte[]{4}, VcChangeDescription.EMPTY);
            assertThatThrownBy(() -> repo.pull(peer, source, main)).isInstanceOf(GitOperationException.class);
            assertThat(repo.refs()).containsExactlyEntriesOf(Map.of(main.value(), local.toHex()));
            assertThat(peer.refs()).containsExactlyEntriesOf(Map.of(source.value(), remote.toHex()));
        }
    }

    @Test
    void pullRejectsNonCommitAndProxyDestination(@TempDir Path root) throws Exception {
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), Map.of())) {
            NativeGitRepository peer = factory.create("local:origin", GitAuthorizer.none())
                    .valueOrFailure("peer");
            NativeGitRepository repo = factory.create("local:copy", GitAuthorizer.none())
                    .valueOrFailure("copy");
            RefId main = new RefId("refs/heads/main");
            assertThatThrownBy(() -> repo.pull(peer, main, new RefId("refs/tags/release")))
                    .isInstanceOf(IllegalArgumentException.class);
            ObjectId blob = peer.writeObject(GitObjectType.BLOB, new byte[]{1});
            RefUpdate create = new RefUpdate(main, Optional.empty(), Optional.of(blob));
            peer.requireSuccess(List.of(peer.updateRef(create)));
            assertThatThrownBy(() -> repo.pull(peer, main, main))
                    .isInstanceOf(GitOperationException.class).hasMessageContaining("commit");
            assertThat(repo.refs()).isEmpty();

            NativeGitRepository proxy = factory.create("proxy://git+" + root.resolve("missing.git").toUri(),
                    GitAuthorizer.none()).valueOrFailure("proxy");
            assertThatThrownBy(() -> proxy.pull(peer, main, main))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void pullPreservesABranchCreatedDuringTransfer() throws Exception {
        RefId main = new RefId("refs/heads/main");
        try (NativeGitRepository local = NativeGitRepository.createInMemory(
                RepositoryName.parse("copy"), runtime.events());
             NativeGitRepository source = NativeGitRepository.createInMemory(
                     RepositoryName.parse("origin"), runtime.events())) {
            source.ref("main").file("data").write(null, new byte[]{1}, VcChangeDescription.EMPTY);
            GitRepository peer = new NativeGitRepository("racing", source) {
                @Override
                public void fetch(Fetch selection) throws IOException {
                    super.fetch(selection);
                    local.ref("main").file("data").write(null, new byte[]{2}, VcChangeDescription.EMPTY);
                }
            };
            assertThatThrownBy(() -> local.pull(peer, main, main))
                    .isInstanceOf(GitRefConflictException.class);
            assertThat(local.ref("main").<byte[], IOException>read(files -> files.entry("data").readBytes()))
                    .containsExactly(2);
        }
    }

    @Test
    void selectsPushCommandsFromCurrentUpstreamBeforeCheckingForNoOp(@TempDir Path root) throws Exception {
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), Map.of())) {
            Path upstream = root.resolve("upstream.git");
            GitFileClientTransport.openOrInitialize(upstream, true);
            GitRepository client = new GitClientRepository(upstream.toUri(), new GitFileClientTransport(),
                    GitClientOptions.defaults());
            GitRepository proxy = factory.create("proxy://git+" + upstream.toUri(), GitAuthorizer.none())
                    .valueOrFailure("proxy");
            NativeGitRepository work = factory.create("local:work", GitAuthorizer.none()).valueOrFailure("work");
            RefId main = new RefId("refs/heads/main");
            CommitId first = work.ref(main.value()).file("data").write(null, new byte[]{1}, VcChangeDescription.EMPTY);
            RefUpdate create = new RefUpdate(main, Optional.empty(), Optional.of(first));
            assertThat(work.push(proxy, List.of(create), false).refs().getFirst().status())
                    .isEqualTo(RefUpdateResult.Status.APPLIED);
            CommitId next = work.ref(main.value()).file("data").write(first, new byte[]{2}, VcChangeDescription.EMPTY);
            RefUpdate advance = new RefUpdate(main, Optional.of(first), Optional.of(next));
            assertThat(work.push(client, List.of(advance), false).refs().getFirst().status())
                    .isEqualTo(RefUpdateResult.Status.APPLIED);

            RefUpdate stale = new RefUpdate(main, Optional.of(first), Optional.of(first));
            GitRepository.PushResult result = work.push(proxy, List.of(stale), false);
            assertThat(result.advertised()).containsEntry(main.value(), next.toHex());
            assertThat(result.refs().getFirst().status()).isEqualTo(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
        }
    }

    @ParameterizedTest
    @EnumSource(Peer.class)
    void pushesAndFetchesWithoutOverwritingLocalMain(Peer kind, @TempDir Path root) throws Exception {
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), Map.of())) {
            Path upstream = root.resolve("upstream.git");
            if (kind != Peer.LOCAL) GitFileClientTransport.openOrInitialize(upstream, true);
            GitRepository peer = switch (kind) {
                case LOCAL -> factory.create("local:origin", GitAuthorizer.none()).valueOrFailure("origin");
                case PROXY -> factory.create("proxy://git+" + upstream.toUri(), GitAuthorizer.none())
                        .valueOrFailure("proxy");
                case CLIENT -> new GitClientRepository(upstream.toUri(), new GitFileClientTransport(),
                        GitClientOptions.defaults());
            };
            NativeGitRepository writer = factory.create("local:writer", GitAuthorizer.none())
                    .valueOrFailure("writer");
            NativeGitRepository reader = factory.create("local:reader", GitAuthorizer.none())
                    .valueOrFailure("reader");
            RefId main = new RefId("refs/heads/main");
            RefId tracking = new RefId("refs/remotes/origin/main");
            CommitId local = reader.ref(main.value()).file("data")
                    .write(null, new byte[]{1}, VcChangeDescription.EMPTY);
            CommitId tip = writer.ref(main.value()).file("data")
                    .write(null, new byte[]{2}, VcChangeDescription.EMPTY);
            RefUpdate create = new RefUpdate(main, Optional.empty(), Optional.of(tip));
            assertThat(writer.push(peer, List.of(create), false).refs()).extracting(RefUpdateResult::status)
                    .containsExactly(RefUpdateResult.Status.APPLIED);

            RefUpdate stale = new RefUpdate(main, Optional.empty(), Optional.of(local));
            assertThat(reader.push(peer, List.of(stale), false).refs()).extracting(RefUpdateResult::status)
                    .containsExactly(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);

            assertThat(reader.fetch(peer, main, tracking)).containsEntry(main.value(), tip.toHex());
            assertThat(reader.refs()).containsEntry(main.value(), local.toHex())
                    .containsEntry(tracking.value(), tip.toHex());
            assertThat(reader.ref(tracking.value()).file("data").read(tip)).containsExactly(2);
        }
    }
}
