package pro.deta.orion.git.sync;

import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.schema.orion.v2.RepositoryRemote;

public record LocalRemoteProfile(GitRepository peer) implements GitRemoteProfile {
    @Override
    public GitRemoteGateway open(RepositoryRemote remote) {
        return new SmartHttpGitRemoteGateway(peer, GitCredentials.none());
    }
}
