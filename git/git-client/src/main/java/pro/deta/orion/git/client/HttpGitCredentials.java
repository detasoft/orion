package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;
import java.util.Objects;

public sealed class HttpGitCredentials extends GitCredentials permits GitHubGitCredentials {
    HttpGitCredentials(GitCredentialKind kind, String username, Source<char[]> source) {
        super(kind, username, Objects.requireNonNull(source));
    }

    public static HttpGitCredentials basic(String username, char[] password) {
        return basic(username, new Owned(password, true));
    }

    public static HttpGitCredentials basic(String username, Source<char[]> password) {
        return new HttpGitCredentials(GitCredentialKind.PASSWORD, username, password);
    }

    public static HttpGitCredentials token(char[] token) {
        return token(new Owned(token, false));
    }

    public static HttpGitCredentials token(Source<char[]> token) {
        return new HttpGitCredentials(GitCredentialKind.TOKEN, "", token);
    }

    @Override
    void checkAddress(URI uri) throws GitClientTransportException {
        GitSmartHttpClientTransport.validate(uri, true);
        String user = username();
        if (kind() == GitCredentialKind.PASSWORD
                && (user.isBlank() || user.indexOf(':') >= 0 || user.indexOf('\n') >= 0 || user.indexOf('\r') >= 0)) {
            throw new GitClientTransportException(GitClientFailure.Kind.AUTHENTICATION_FAILED, false,
                    "Invalid Basic authentication username");
        }
    }
}
