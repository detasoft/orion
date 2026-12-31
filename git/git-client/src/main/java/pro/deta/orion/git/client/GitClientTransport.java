package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import java.net.URI;

interface GitClientTransport {
    GitClientTransportSession open(
            InitialRequestService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException;
}
