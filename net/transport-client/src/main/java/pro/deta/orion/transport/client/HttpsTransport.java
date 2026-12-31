package pro.deta.orion.transport.client;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;

/** An {@link HttpTransport} whose origin uses TLS. */
public final class HttpsTransport extends HttpTransport {
    HttpsTransport(URI uri, Credentials credentials, Duration connectTimeout) {
        super(uri, credentials, connectTimeout);
    }

    HttpsTransport(URI uri, HttpsCredentials tls, Duration connectTimeout) {
        super(uri, tls.auth(), connectTimeout, HttpClient.newBuilder().sslContext(tls.context()));
    }
}
