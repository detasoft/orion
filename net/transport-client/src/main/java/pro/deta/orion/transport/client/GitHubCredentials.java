package pro.deta.orion.transport.client;

import java.net.URI;

/** GitHub HTTPS credentials. A fixed token is copied and cleared on close; a source is asked on each request. */
public final class GitHubCredentials extends HttpCredentials {
    public GitHubCredentials(char[] token) {
        this(new Owned(token, false));
    }

    public GitHubCredentials(Source<char[]> token) {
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
