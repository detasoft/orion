package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.Objects;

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
            HttpClient httpClient, GitCredentials credentials) {
        Objects.requireNonNull(scheme, "scheme");
        Objects.requireNonNull(credentials, "credentials");
        return switch (scheme) {
            case FILE, GIT -> (service, uri, options) -> {
                credentials.requireOpen();
                if (credentials.kind() != GitCredentialKind.NONE) {
                    throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                            "Credential kind is not supported by the selected Git transport");
                }
                return (scheme == GitTransportScheme.FILE ? new GitFileClientTransport() : new GitTcpClientTransport())
                        .open(service, uri, options);
            };
            case SSH -> GitSshClientTransport.strictKnownHosts(credentials.knownHosts(), credentials);
            case HTTP, HTTPS -> new GitSmartHttpClientTransport(httpClient, credentials, scheme == GitTransportScheme.HTTP);
        };
    }
}
