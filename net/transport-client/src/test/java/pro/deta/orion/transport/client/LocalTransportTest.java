package pro.deta.orion.transport.client;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LocalTransportTest {
    @Test
    void passesEachArgumentUnchanged() throws Exception {
        CommandTransport transport = Transports.command(
                URI.create("file:///tmp"), Credentials.none(), Duration.ofSeconds(30));
        try (TransportConnection command = transport.exec(List.of("printf", "%s|", "a b", "it's"))) {
            assertThat(new String(command.input().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("a b|it's|");
        }
    }
}
