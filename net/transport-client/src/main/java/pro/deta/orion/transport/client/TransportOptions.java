package pro.deta.orion.transport.client;

import java.time.Duration;
import java.util.Objects;

public record TransportOptions(Duration connectTimeout, Duration authenticationTimeout) {
    public TransportOptions {
        Objects.requireNonNull(connectTimeout, "connectTimeout");
        Objects.requireNonNull(authenticationTimeout, "authenticationTimeout");
    }

    public static TransportOptions defaults() {
        return new TransportOptions(Duration.ofSeconds(30), Duration.ofSeconds(30));
    }
}
