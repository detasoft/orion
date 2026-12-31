package pro.deta.orion.transport.client;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.util.Objects;

/**
 * HTTPS trust and optional client identity for one TLS context. The context is borrowed.
 * Closing these credentials also closes the supplied HTTP credentials.
 */
public final class HttpsCredentials extends Credentials {
    private final SSLContext context;
    private final Credentials auth;

    public HttpsCredentials(SSLContext context) {
        this(context, Credentials.none());
    }

    public HttpsCredentials(SSLContext context, HttpCredentials auth) {
        this(context, (Credentials) auth);
    }

    private HttpsCredentials(SSLContext context, Credentials auth) {
        super(null);
        this.context = Objects.requireNonNull(context, "context");
        this.auth = Objects.requireNonNull(auth, "auth");
    }

    SSLContext context() { return context; }
    Credentials auth() { return auth; }

    @Override
    public boolean supports(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                && uri.getRawUserInfo() == null && auth.supports(uri);
    }

    @Override
    public void close() {
        super.close();
        auth.close();
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HttpsCredentials that && context.equals(that.context) && auth.equals(that.auth);
    }

    @Override
    public int hashCode() { return Objects.hash(context, auth); }
}
