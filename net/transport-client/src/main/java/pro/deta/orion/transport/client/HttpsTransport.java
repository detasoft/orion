package pro.deta.orion.transport.client;

import java.net.URI;
import java.time.Duration;

/** An {@link HttpTransport} whose origin uses TLS. */
public final class HttpsTransport extends HttpTransport {
    HttpsTransport(URI uri, Credentials credentials, Duration connectTimeout) {
        super(uri, credentials, connectTimeout);
    }
}
