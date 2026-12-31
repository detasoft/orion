package pro.deta.orion.git.client;

import pro.deta.orion.transport.client.Credentials;

import java.net.URI;

interface GitClientTransport {
    GitClientTransportSession open(
            GitClientService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException;

    static void checkCredentials(URI uri, Credentials credentials) throws GitClientTransportException {
        try {
            credentials.validate(uri);
        } catch (IllegalArgumentException failure) {
            throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                    failure.getMessage(), failure);
        }
    }
}
