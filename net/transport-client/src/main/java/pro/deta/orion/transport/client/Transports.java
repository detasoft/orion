package pro.deta.orion.transport.client;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

/**
 * Opens transports by capability. Each method rejects a URI scheme or credentials it does not support with
 * {@link IllegalArgumentException} before any secret is read.
 */
public final class Transports {
    private Transports() {}

    /** Runs commands locally for {@code file} URIs or remotely for {@code ssh} URIs. */
    public static CommandTransport command(URI uri, Credentials credentials, Duration timeout) {
        return switch (scheme(uri, credentials)) {
            case "file" -> new LocalTransport();
            case "ssh" -> sshTransport(uri, credentials, new TransportOptions(timeout, timeout));
            default -> throw new IllegalArgumentException("Commands require a file or ssh URI");
        };
    }

    /** SSH credentials support only {@code ssh} URIs, so validating them also checks the scheme. */
    public static SshTransport ssh(URI uri, Credentials credentials, TransportOptions options) {
        scheme(uri, credentials);
        return sshTransport(uri, credentials, options);
    }

    private static SshTransport sshTransport(URI uri, Credentials credentials, TransportOptions options) {
        if (!(credentials instanceof SshCredentials ssh)) {
            throw new IllegalArgumentException("SSH requires SSH credentials");
        }
        return new SshTransport(uri, ssh, Objects.requireNonNull(options, "options"));
    }

    /** Returns an {@link HttpsTransport} for {@code https} URIs. */
    public static HttpTransport http(URI uri, Credentials credentials, Duration timeout) {
        return switch (scheme(uri, credentials)) {
            case "http" -> new HttpTransport(uri, credentials, timeout);
            case "https" -> credentials instanceof HttpsCredentials tls
                    ? new HttpsTransport(uri, tls, timeout) : new HttpsTransport(uri, credentials, timeout);
            default -> throw new IllegalArgumentException("HTTP requires an http or https URI");
        };
    }

    /** A plain TCP endpoint; only anonymous credentials are accepted. */
    public static TcpTransport tcp(String host, int port, Credentials credentials, Duration timeout) {
        if (!(credentials instanceof Credentials.Anonymous)) {
            throw new IllegalArgumentException("TCP accepts no credentials");
        }
        credentials.requireOpen();
        return new TcpTransport(host, port, timeout);
    }

    private static String scheme(URI uri, Credentials credentials) {
        Objects.requireNonNull(uri, "uri");
        credentials.validate(uri);
        return uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    }
}
