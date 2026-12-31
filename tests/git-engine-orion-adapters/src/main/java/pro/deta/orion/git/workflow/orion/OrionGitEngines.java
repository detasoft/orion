package pro.deta.orion.git.workflow.orion;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.client.GitSmartHttpClientTransport;
import pro.deta.orion.git.client.GitTransportScheme;
import pro.deta.orion.git.workflow.GitCapability;
import pro.deta.orion.git.workflow.GitClient;
import pro.deta.orion.git.workflow.GitServer;

import java.util.EnumSet;
import java.util.Set;

public final class OrionGitEngines {
    static final Set<GitCapability> CLIENT_CAPABILITIES = GitCapability.symmetric();
    static final Set<GitCapability> SERVER_CAPABILITIES = serverCapabilities();

    private OrionGitEngines() {
    }

    public static GitClient client() {
        return new OrionGitClient();
    }

    public static GitServer server() {
        return new OrionGitServer();
    }

    public static GitServer httpServer() {
        return new OrionGitServer(GitTransportScheme.HTTP);
    }

    public static GitServer sshServer() {
        return new OrionGitServer(GitTransportScheme.SSH);
    }

    public static GitClient httpClient() {
        return new OrionGitClient(new GitSmartHttpClientTransport(
                null, Credentials.none(), true));
    }

    public static GitClient sshClient() {
        return new OrionGitClient(GitClientTransport.forScheme(
                GitTransportScheme.SSH, null, OrionGitServer.sshCredentials()));
    }

    private static Set<GitCapability> serverCapabilities() {
        Set<GitCapability> capabilities = EnumSet.copyOf(GitCapability.symmetric());
        capabilities.add(GitCapability.CREATE_MISSING_REPOSITORY_ON_PUSH);
        return Set.copyOf(capabilities);
    }
}
