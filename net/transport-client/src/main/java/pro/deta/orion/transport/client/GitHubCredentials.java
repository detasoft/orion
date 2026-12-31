package pro.deta.orion.transport.client;

import java.net.URI;

/** GitHub HTTPS credentials. The token is copied and cleared on close. */
public sealed class GitHubCredentials extends HttpCredentials permits GitHubAppCredentials {
    public GitHubCredentials(char[] token) {
        this(new Owned(token, false));
    }

    GitHubCredentials(Source<char[]> token) {
        super("x-access-token", token, false);
    }

    public static boolean isGitHub(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && "github.com".equalsIgnoreCase(uri.getHost())
                && uri.getUserInfo() == null && uri.getQuery() == null && uri.getFragment() == null
                && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    @Override
    public boolean supports(URI uri) {
        return isGitHub(uri);
    }
}
