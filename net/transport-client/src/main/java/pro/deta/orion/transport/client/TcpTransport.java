package pro.deta.orion.transport.client;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.Objects;

/** A plain TCP endpoint without authentication. Each connection belongs to the caller, who must close it. */
public final class TcpTransport implements Transport {
    private final String host;
    private final int port;
    private final Duration connectTimeout;

    TcpTransport(URI uri, TransportOptions options) {
        if (uri.getHost() == null || uri.getHost().isBlank() || uri.getPort() < 1 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("TCP URI requires a host and port");
        }
        if (uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("TCP URI contains unsupported components");
        }
        this.host = uri.getHost();
        this.port = uri.getPort();
        this.connectTimeout = options.connectTimeout();
    }

    /** Connects within the configured connect timeout; each read on the socket waits at most {@code readTimeout}. */
    public Socket connect(Duration readTimeout) throws TransportException {
        int readMillis = millis(Objects.requireNonNull(readTimeout, "readTimeout"));
        int connectMillis = millis(connectTimeout);
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), connectMillis);
            socket.setSoTimeout(readMillis);
            return socket;
        } catch (IOException failure) {
            try {
                socket.close();
            } catch (IOException closing) {
                failure.addSuppressed(closing);
            }
            if (failure instanceof SocketTimeoutException) {
                throw new TransportException(TransportException.Kind.TIMEOUT, "TCP connection timed out", failure);
            }
            throw new TransportException(TransportException.Kind.UNAVAILABLE, "TCP connection failed", failure);
        }
    }

    /** Socket timeouts count whole milliseconds and treat zero as no limit, so shorter values are refused. */
    private static int millis(Duration timeout) {
        if (timeout.compareTo(Duration.ofMillis(1)) < 0) {
            throw new IllegalArgumentException("TCP timeouts must be at least one millisecond");
        }
        return (int) Math.min(timeout.toMillis(), Integer.MAX_VALUE);
    }
}
