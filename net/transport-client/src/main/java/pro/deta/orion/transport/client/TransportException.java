package pro.deta.orion.transport.client;

import java.io.IOException;
import java.security.PublicKey;
import java.util.Objects;
import java.util.Optional;

/** A transport failure classified so callers can map it to their own failure kinds. */
public final class TransportException extends IOException {
    public enum Kind { UNSUPPORTED, HOST_KEY, AUTHENTICATION, TIMEOUT, UNAVAILABLE }

    private final Kind kind;
    private final PublicKey rejectedHostKey;

    public TransportException(Kind kind, String message, Throwable cause) {
        this(kind, message, cause, null);
    }

    TransportException(Kind kind, String message, Throwable cause, PublicKey rejectedHostKey) {
        super(message, cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.rejectedHostKey = rejectedHostKey;
    }

    public Kind kind() { return kind; }

    public boolean retryable() { return kind == Kind.TIMEOUT || kind == Kind.UNAVAILABLE; }

    /** The server key that was refused, present only for {@link Kind#HOST_KEY}. */
    public Optional<PublicKey> rejectedHostKey() { return Optional.ofNullable(rejectedHostKey); }
}
