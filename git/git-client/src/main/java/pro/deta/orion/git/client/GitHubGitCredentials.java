package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;

/** GitHub HTTPS credentials. The token is copied and cleared on close. */
public sealed class GitHubGitCredentials extends HttpGitCredentials permits GitHubAppGitCredentials {
    public GitHubGitCredentials(char[] token) {
        this(new Owned(token, false));
    }

    GitHubGitCredentials(Source<char[]> token) {
        super(GitCredentialKind.PASSWORD, "x-access-token", token);
    }

    public static void requireRepository(URI uri) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"github.com".equalsIgnoreCase(uri.getHost())
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException("Expected an HTTPS repository on github.com");
        }
    }

    @Override
    void checkAddress(URI uri) {
        requireRepository(uri);
    }

    public GitClientTransport transport() {
        requireOpen();
        return new GitSmartHttpClientTransport(null, this, false);
    }
}
