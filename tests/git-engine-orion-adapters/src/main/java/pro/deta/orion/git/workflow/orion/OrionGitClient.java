package pro.deta.orion.git.workflow.orion;

import pro.deta.orion.git.client.GitClientFailure;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.git.client.GitClientResult;
import pro.deta.orion.git.client.GitReceivePackResult;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.workflow.GitCapability;
import pro.deta.orion.git.workflow.GitClient;
import pro.deta.orion.git.workflow.GitRemoteRepository;
import pro.deta.orion.git.workflow.GitWorkTree;

import java.net.URI;
import java.nio.file.Path;
import java.util.Set;

final class OrionGitClient implements GitClient {
    private final Credentials credentials;

    OrionGitClient() {
        this(Credentials.none());
    }

    OrionGitClient(Credentials credentials) {
        this.credentials = credentials;
    }

    @Override
    public String name() {
        return "orion";
    }

    @Override
    public Set<GitCapability> capabilities() {
        return OrionGitEngines.CLIENT_CAPABILITIES;
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public GitWorkTree init(Path directory) throws Exception {
        return OrionGitWorkTree.create(this, directory);
    }

    @Override
    public GitWorkTree clone(String remoteUri, Path directory) throws Exception {
        OrionGitWorkTree workTree = OrionGitWorkTree.create(this, directory);
        try {
            workTree.addRemote("origin", new GitRemoteRepository(directory, remoteUri));
            if (workTree.fetchBranch("origin", "main")) {
                workTree.updateRef("refs/heads/main", "refs/remotes/origin/main");
            }
            return workTree;
        } catch (Exception | Error failure) {
            workTree.close();
            throw failure;
        }
    }

    GitClientRepository repository(GitRemoteRepository remote) {
        return GitClientRepository.open(URI.create(remote.uri()), credentials);
    }

    static <T> T requireSuccess(GitClientResult<T> result, String operation) {
        if (result instanceof GitClientResult.Success<T> success) {
            return success.value();
        }
        GitClientFailure failure = ((GitClientResult.Failed<T>) result).failure();
        throw new IllegalStateException(
                "Orion " + operation + " failed during " + failure.phase()
                        + " (" + failure.kind() + "): " + failure.message(),
                failure.cause());
    }

    static void requireAccepted(GitReceivePackResult result) {
        if (!result.accepted()) {
            throw new IllegalStateException(
                    "Orion push was rejected: unpack=" + result.unpackStatus() + ", refs=" + result.refs());
        }
    }
}
