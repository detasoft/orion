package pro.deta.orion.transport.client;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;

public final class Transports {
    private Transports() {}

    /** Applies the same timeout separately to connection and authentication. */
    public static Transport open(URI uri, Credentials credentials, Duration timeout) {
        return open(uri, credentials, new TransportOptions(timeout, timeout));
    }

    /** Selects the transport for the URI scheme and rejects mismatched credentials before any secret is read. */
    public static Transport open(URI uri, Credentials credentials, TransportOptions options) {
        Objects.requireNonNull(uri, "uri");
        Objects.requireNonNull(options, "options");
        credentials.validate(uri);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        return switch (scheme) {
            case "file" -> new LocalTransport();
            case "ssh" -> {
                if (!(credentials instanceof SshCredentials ssh)) {
                    throw new IllegalArgumentException("SSH requires SSH credentials");
                }
                yield new SshTransport(uri, ssh, options);
            }
            case "http" -> new HttpTransport(uri, credentials, options);
            case "https" -> new HttpsTransport(uri, credentials, options);
            case "tcp" -> new TcpTransport(uri, options);
            default -> throw new IllegalArgumentException("Unsupported transport scheme: " + scheme);
        };
    }
}
