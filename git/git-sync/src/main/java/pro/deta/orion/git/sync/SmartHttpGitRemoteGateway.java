package pro.deta.orion.git.sync;

import pro.deta.orion.git.client.GitClientException;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public final class SmartHttpGitRemoteGateway implements GitRemoteGateway {
    private static final String NULL_ID = "0".repeat(40);
    private static final String HEAD_PREFIX = "refs/heads/";
    private static final String TRACKING_PREFIX = "refs/remotes/upstream/";
    private final GitRepository peer;
    private final GitCredentials credentials;

    SmartHttpGitRemoteGateway(GitRepository peer, GitCredentials credentials) {
        this.peer = Objects.requireNonNull(peer);
        this.credentials = Objects.requireNonNull(credentials);
    }

    @Override
    public CommitId pull(NativeGitRepository repository, RefId source, RefId target) throws IOException {
        return repository.pull(peer, source, target);
    }

    @Override
    public GitHeads fetchHeads(NativeGitRepository repository) throws GitRemoteException {
        try {
            return new GitHeads(repository.fetch(peer, name -> name.startsWith(HEAD_PREFIX)
                    ? tracking(name) : null));
        } catch (GitClientException error) {
            throw GitRemoteException.client("fetch", error.failure());
        } catch (NativeGitRepository.IncompleteFetchException error) {
            throw GitRemoteException.local("complete object validation", false, error);
        } catch (IOException | RuntimeException error) {
            throw GitRemoteException.local("fetch publication", true, error);
        }
    }

    @Override
    public GitHeads listHeads() throws GitRemoteException {
        try {
            Map<String, String> heads = new HashMap<>();
            for (Map.Entry<String, String> ref : peer.refs().entrySet()) {
                if (ref.getKey().startsWith(HEAD_PREFIX)) heads.put(ref.getKey(), ref.getValue());
            }
            return new GitHeads(heads);
        } catch (GitClientException error) {
            throw GitRemoteException.client("head discovery", error.failure());
        } catch (IOException error) {
            throw GitRemoteException.local("head discovery", true, error);
        }
    }

    @Override
    public GitPushOutcome pushHead(NativeGitRepository repository, String refName,
            String expectedRemoteId, String desiredId) throws GitRemoteException {
        GitBranchPlan.requireHead(refName);
        RefUpdate update = RefUpdate.fromWire(refName, expectedRemoteId == null ? NULL_ID : expectedRemoteId,
                Objects.requireNonNull(desiredId));
        GitRepository.PushResult result;
        try {
            result = repository.push(peer, List.of(update), false);
        } catch (GitClientException error) {
            throw GitRemoteException.client("push", error.failure());
        } catch (IOException error) {
            throw GitRemoteException.local("push", true, error);
        }
        String observed = result.advertised().get(refName);
        GitPushOutcome.Status status;
        if (desiredId.equals(observed)) {
            status = GitPushOutcome.Status.ALREADY_CURRENT;
        } else if (!Objects.equals(expectedRemoteId, observed)) {
            status = GitPushOutcome.Status.REMOTE_CHANGED;
        } else if (result.refs().getFirst().status() == RefUpdateResult.Status.APPLIED) {
            status = GitPushOutcome.Status.APPLIED;
        } else {
            status = GitPushOutcome.Status.REJECTED;
        }
        if (status == GitPushOutcome.Status.APPLIED || status == GitPushOutcome.Status.ALREADY_CURRENT) {
            String tracking = tracking(refName);
            RefUpdate ref = RefUpdate.fromWire(tracking, repository.refs().getOrDefault(tracking, NULL_ID), desiredId);
            if (repository.updateRefs(List.of(ref), true).getFirst().status() != RefUpdateResult.Status.APPLIED) {
                throw GitRemoteException.local("tracking ref publication", true, null);
            }
        }
        return new GitPushOutcome(status, Optional.ofNullable(observed));
    }

    private static String tracking(String name) {
        return TRACKING_PREFIX + name.substring(HEAD_PREFIX.length());
    }

    @Override
    public void close() {
        credentials.close();
    }
}
