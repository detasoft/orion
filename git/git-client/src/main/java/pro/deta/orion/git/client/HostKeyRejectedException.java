package pro.deta.orion.git.client;

import java.io.IOException;
import java.security.PublicKey;
import java.util.Objects;

/**
 * The key rejected by the configured known hosts, bound to the requested host and port.
 * This evidence does not authorize trusting the key or bypassing configured trust.
 */
public final class HostKeyRejectedException extends IOException {
    private final String host;
    private final int port;
    private final PublicKey serverKey;

    HostKeyRejectedException(String host, int port, PublicKey serverKey, Throwable cause) {
        super("Git SSH server host key was rejected", cause);
        this.host = Objects.requireNonNull(host, "host");
        this.port = port;
        this.serverKey = Objects.requireNonNull(serverKey, "serverKey");
    }

    public String host() { return host; }

    public int port() { return port; }

    public PublicKey serverKey() { return serverKey; }
}
