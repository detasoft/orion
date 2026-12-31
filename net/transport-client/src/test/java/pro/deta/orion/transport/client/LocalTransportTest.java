package pro.deta.orion.transport.client;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class LocalTransportTest {
    @Test
    void passesEachArgumentUnchanged() throws Exception {
        CommandTransport transport = (CommandTransport) Transports.open(
                URI.create("file:///tmp"), Credentials.none(), TransportOptions.defaults());
        try (TransportConnection command = transport.exec(List.of("printf", "%s|", "a b", "it's"))) {
            assertThat(new String(command.input().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("a b|it's|");
        }
    }
}
