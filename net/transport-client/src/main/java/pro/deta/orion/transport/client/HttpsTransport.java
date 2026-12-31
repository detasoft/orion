package pro.deta.orion.transport.client;

import java.net.URI;

/** An {@link HttpTransport} whose origin uses TLS. */
public final class HttpsTransport extends HttpTransport {
    HttpsTransport(URI uri, Credentials credentials, TransportOptions options) {
        super(uri, credentials, options);
    }
}
