package pro.deta.orion.git.workflow.orion;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.proxy.GitAuthorizer;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.VcChangeDescription;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class GitRepositoryExchangeTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    enum Peer { LOCAL, PROXY, CLIENT }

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
