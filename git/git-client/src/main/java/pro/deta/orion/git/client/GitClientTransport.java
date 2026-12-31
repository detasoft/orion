package pro.deta.orion.git.client;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.SshCredentials;

import java.net.URI;
import java.net.http.HttpClient;
import java.util.Objects;
import java.util.Set;

public interface GitClientTransport {
    GitClientTransportSession open(
            GitClientService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException;

    static GitTransportScheme validateRemote(URI uri, Credentials credentials) {
        credentials.validate(uri);
        try {
            GitTransportScheme scheme = GitTransportScheme.from(uri);
            switch (scheme) {
                case SSH -> GitSshClientTransport.validate(uri);
                case HTTP, HTTPS -> GitSmartHttpClientTransport.validate(uri, true);
                default -> { }
            }
            return scheme;
        } catch (GitClientTransportException invalid) {
            throw new IllegalArgumentException(invalid.getMessage(), invalid);
        }
    }

    static void checkCredentials(URI uri, Credentials credentials) throws GitClientTransportException {
        try {
            credentials.validate(uri);
        } catch (IllegalArgumentException failure) {
            throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                    failure.getMessage(), failure);
        }
    }

    /**
     * Selects the transport for a scheme. Credentials are checked when a session opens;
     * supplied HTTP clients and credentials remain caller-owned. SSH sessions own their strict known-host client.
     */
    static GitClientTransport forScheme(GitTransportScheme scheme,
            HttpClient httpClient, Credentials credentials) {
        Objects.requireNonNull(scheme, "scheme");
        Objects.requireNonNull(credentials, "credentials");
        return switch (scheme) {
            case FILE, GIT -> (service, uri, options) -> {
                if (!(credentials instanceof Credentials.Anonymous)) {
                    throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                            "Credential kind is not supported by the selected Git transport");
                }
                credentials.validate(uri);
                return (scheme == GitTransportScheme.FILE ? new GitCommandClientTransport(credentials)
                        : new GitTcpClientTransport()).open(service, uri, options);
            };
            case SSH -> GitSshClientTransport.strictKnownHosts(
                    credentials instanceof SshCredentials ssh ? ssh.knownHosts() : Set.of(), credentials);
            case HTTP, HTTPS -> new GitSmartHttpClientTransport(httpClient, credentials, scheme == GitTransportScheme.HTTP);
        };
    }
}
