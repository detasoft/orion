package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.Set;

public interface GitClientTransport {
    GitClientTransportSession open(
            GitClientService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException;

    /**
     * Selects the transport for a scheme. Credentials are checked when a session opens;
     * supplied HTTP clients and credentials remain caller-owned. SSH sessions own their strict known-host client.
     */
    static GitClientTransport forScheme(GitTransportScheme scheme,
            HttpClient httpClient, GitCredentials credentials, Set<String> knownHosts) {
        Objects.requireNonNull(scheme, "scheme");
        Objects.requireNonNull(credentials, "credentials");
        return switch (scheme) {
            case FILE, GIT -> (service, uri, options) -> {
                credentials.validateFor(uri, GitCredentialKind.NONE);
                return (scheme == GitTransportScheme.FILE ? new GitFileClientTransport() : new GitTcpClientTransport())
                        .open(service, uri, options);
            };
            case SSH -> GitSshClientTransport.strictKnownHosts(knownHosts, credentials);
            case HTTP, HTTPS -> new GitSmartHttpClientTransport(httpClient, credentials, scheme == GitTransportScheme.HTTP);
        };
    }
}
