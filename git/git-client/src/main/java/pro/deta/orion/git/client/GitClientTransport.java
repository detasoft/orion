package pro.deta.orion.git.client;

import java.net.URI;

interface GitClientTransport {
    GitClientTransportSession open(
            GitClientService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException;
}
