package pro.deta.orion.transport.client;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TcpTransportTest {
    @Test
    void connectsAndLimitsEachRead() throws Exception {
        try (ServerSocket server = new ServerSocket(0);
             TransportConnection connection = open(server.getLocalPort()).connect(Duration.ofMillis(200));
             Socket accepted = server.accept()) {
            accepted.setSoTimeout(2000);
            connection.output().write('q');
            connection.output().flush();
            assertThat(accepted.getInputStream().read()).isEqualTo('q');
            accepted.getOutputStream().write('x');
            assertThat(connection.input().read()).isEqualTo('x');
            assertThatThrownBy(() -> connection.input().read()).isInstanceOf(SocketTimeoutException.class);
        }
    }

    @Test
    void reportsARefusedConnectionAsUnavailable() throws Exception {
        int port;
        try (ServerSocket closed = new ServerSocket(0)) {
            port = closed.getLocalPort();
        }
        TcpTransport transport = open(port);

        assertThatThrownBy(() -> transport.connect(Duration.ofSeconds(1)))
                .isInstanceOfSatisfying(TransportException.class,
                        failure -> assertThat(failure.kind()).isEqualTo(TransportException.Kind.UNAVAILABLE));
    }

    @Test
    void refusesASubMillisecondReadTimeoutBeforeConnecting() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            server.setSoTimeout(200);
            TcpTransport transport = open(server.getLocalPort());

            assertThatThrownBy(() -> transport.connect(Duration.ofNanos(1))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(server::accept).isInstanceOf(SocketTimeoutException.class);
        }
    }

    private static TcpTransport open(int port) {
        return (TcpTransport) Transports.open(URI.create("tcp://127.0.0.1:" + port), Credentials.none(),
                TransportOptions.defaults());
    }
}
