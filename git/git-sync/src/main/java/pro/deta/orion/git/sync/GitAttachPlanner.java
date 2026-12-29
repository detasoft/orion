package pro.deta.orion.git.sync;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

public final class GitAttachPlanner {
    @FunctionalInterface
    interface Ancestry<T, E extends Exception> {
        boolean isAncestor(T ancestor, T descendant) throws E;
    }

    public GitAttachPlan plan(
            GitHeads localHeads,
            GitHeads upstreamHeads,
            GitCommitRelationships relationships) {
        Map<String, String> local = Objects.requireNonNull(localHeads, "localHeads").heads();
        Map<String, String> upstream = Objects.requireNonNull(upstreamHeads, "upstreamHeads").heads();
        Objects.requireNonNull(relationships, "relationships");
        Set<String> refNames = new TreeSet<>(local.keySet());
        refNames.addAll(upstream.keySet());
        List<GitBranchPlan> branches = new ArrayList<>();
        for (String refName : refNames) {
            branches.add(classify(
                    refName,
                    local.get(refName),
                    upstream.get(refName),
                    relationships));
        }
        return new GitAttachPlan(branches);
    }

    private static GitBranchPlan classify(
            String refName,
            String local,
            String upstream,
            GitCommitRelationships relationships) {
        GitBranchAction action = action(local, upstream, relationships::isAncestor);
        Optional<String> mergeBase = action == GitBranchAction.DIVERGED
                ? relationships.mergeBase(local, upstream) : Optional.empty();
        return new GitBranchPlan(
                refName,
                Optional.ofNullable(local),
                Optional.ofNullable(upstream),
                action,
                mergeBase);
    }

    static <T, E extends Exception> GitBranchAction action(T local, T upstream, Ancestry<T, E> ancestry) throws E {
        if (Objects.equals(local, upstream)) return GitBranchAction.NO_OP;
        if (local == null) return GitBranchAction.CREATE_LOCAL;
        if (upstream == null) return GitBranchAction.PUSH_UPSTREAM;
        if (ancestry.isAncestor(local, upstream)) return GitBranchAction.FAST_FORWARD_LOCAL;
        if (ancestry.isAncestor(upstream, local)) return GitBranchAction.PUSH_UPSTREAM;
        return GitBranchAction.DIVERGED;
    }
}
