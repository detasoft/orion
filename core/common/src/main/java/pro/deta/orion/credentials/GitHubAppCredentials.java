package pro.deta.orion.credentials;

public final class GitHubAppCredentials extends GitHubCredentials {
    public GitHubAppCredentials(Source<char[]> installationToken) {
        super(installationToken);
    }
}
