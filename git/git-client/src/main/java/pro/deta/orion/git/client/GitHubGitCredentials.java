package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;

/** GitHub HTTPS credentials. The token is copied and cleared on close. */
public final class GitHubGitCredentials extends GitCredentials {
    public GitHubGitCredentials(char[] token) {
        super(GitCredentialKind.PASSWORD, "x-access-token", token);
        if (token.length == 0) throw new IllegalArgumentException("GitHub token must not be empty");
    }

    public static void requireRepository(URI uri) {
        if (!"https".equalsIgnoreCase(uri.getScheme()) || !"github.com".equalsIgnoreCase(uri.getHost())
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || (uri.getPort() != -1 && uri.getPort() != 443)) {
            throw new IllegalArgumentException("Expected an HTTPS repository on github.com");
        }
    }

    @Override
    void validateFor(URI repositoryUri, GitCredentialKind... supported) throws GitClientTransportException {
        super.validateFor(repositoryUri, supported);
        try {
            requireRepository(repositoryUri);
        } catch (IllegalArgumentException error) {
            throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED,
                    false, error.getMessage(), error);
        }
    }

    public GitClientTransport transport() {
        requireOpen();
        return new GitSmartHttpClientTransport(null, this, false);
    }
}
