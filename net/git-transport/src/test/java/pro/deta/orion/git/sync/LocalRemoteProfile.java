package pro.deta.orion.git.sync;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.schema.orion.v2.RepositoryRemote;

public record LocalRemoteProfile(GitRepository peer) implements GitRemoteProfile {
    @Override
    public GitRemoteGateway open(RepositoryRemote remote) {
        return new SmartHttpGitRemoteGateway(peer, Credentials.none());
    }
}
