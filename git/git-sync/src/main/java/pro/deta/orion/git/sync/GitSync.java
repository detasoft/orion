package pro.deta.orion.git.sync;

import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

/**
 * Borrows two repositories for one branch at a time. A missing branch is created from its peer.
 * Divergence leaves both tips unchanged. Concurrent changes at the destination reject publication.
 */
public final class GitSync {
    private final NativeGitRepository local;
    private final GitRepository peer;

    public GitSync(NativeGitRepository local, GitRepository peer) {
        this.local = Objects.requireNonNull(local);
        this.peer = Objects.requireNonNull(peer);
    }

    public GitBranchAction sync() throws IOException {
        if (!(local.head() instanceof Head.Symbolic symbolic)) {
            throw new GitOperationException("Detached HEAD requires an explicit branch");
        }
        return sync(symbolic.target());
    }

    public GitBranchAction sync(RefId branch) throws IOException {
        NativeGitRepository.BranchTips tips = local.fetchBranch(peer, branch, branch);
        GitBranchAction action;
        try (GitReader reader = local.openReader()) {
            action = GitAttachPlanner.action(tips.local().orElse(null), tips.upstream().orElse(null),
                    reader.graph()::isAncestor);
        }
        switch (action) {
            case CREATE_LOCAL, FAST_FORWARD_LOCAL -> local.requireSuccess(local.updateRefs(
                    List.of(new RefUpdate(branch, tips.local(), tips.upstream())), true));
            case PUSH_UPSTREAM -> {
                RefUpdate update = new RefUpdate(branch, tips.upstream(), tips.local());
                GitRepository.PushResult result = local.push(peer, List.of(update), false);
                if (!"ok".equals(result.unpackStatus()) || result.refs().size() != 1
                        || !result.refs().getFirst().update().equals(update)
                        || result.refs().getFirst().status() != RefUpdateResult.Status.APPLIED) {
                    throw new GitOperationException("Push rejected for " + branch);
                }
            }
            case NO_OP, DIVERGED -> { }
        }
        return action;
    }
}
