package pro.deta.orion.transport.client;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;

/**
 * An HTTP client bound to one origin. It never follows redirects and refuses requests to another origin, so the
 * {@code Authorization} header from {@link #request()} cannot reach a different server. An {@code https} URI
 * yields {@link HttpsTransport}, so callers that need TLS can require that type.
 */
public sealed class HttpTransport implements AutoCloseable permits HttpsTransport {
    private final URI uri;
    private final Credentials credentials;
    private final HttpClient client;

    HttpTransport(URI uri, Credentials credentials, Duration connectTimeout) {
        this(uri, credentials, connectTimeout, HttpClient.newBuilder());
    }

    HttpTransport(URI uri, Credentials credentials, Duration connectTimeout, HttpClient.Builder builder) {
        if (uri.getHost() == null || uri.getHost().isBlank() || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("HTTP URI requires a host and no user information");
        }
        this.uri = uri;
        this.credentials = credentials;
        this.client = builder
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /** Returns a request for the bound URI; each call reads the credential secret again. */
    public HttpRequest.Builder request() throws IOException {
        if (credentials instanceof HttpCredentials http) return http.request(uri);
        credentials.requireOpen();
        return HttpRequest.newBuilder(uri);
    }

    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return client.send(sameOrigin(request), handler);
    }

    public <T> CompletableFuture<HttpResponse<T>> sendAsync(
            HttpRequest request, HttpResponse.BodyHandler<T> handler) {
        return client.sendAsync(sameOrigin(request), handler);
    }

    @Override
    public final void close() {
        client.shutdownNow();
    }

    private HttpRequest sameOrigin(HttpRequest request) {
        credentials.requireOpen();
        URI target = request.uri();
        if (!uri.getScheme().equalsIgnoreCase(target.getScheme())
                || !uri.getHost().equalsIgnoreCase(target.getHost())
                || port(uri) != port(target)) {
            throw new IllegalArgumentException("HTTP request leaves the transport origin");
        }
        return request;
    }

    private static int port(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equals(uri.getScheme().toLowerCase(Locale.ROOT)) ? 443 : 80;
    }
}
