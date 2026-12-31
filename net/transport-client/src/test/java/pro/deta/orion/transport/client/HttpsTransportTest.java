package pro.deta.orion.transport.client;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import pro.deta.orion.test.certificates.TestCertificateChain;
import pro.deta.orion.test.certificates.TestCertificateChain.Authority;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpsTransportTest {
    @Test
    void trustsPrivateAuthorityOnlyForTheConfiguredClient() throws Exception {
        Authority ca = TestCertificateChain.root("Private CA");
        HttpsServer server = startServer(ca, false);
        try (Credentials credentials = new HttpsCredentials(TestCertificateChain.context(ca, null))) {
            assertThat(get(server, credentials)).isEqualTo(204);
            assertThatThrownBy(() -> get(server, Credentials.none())).isInstanceOf(SSLHandshakeException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void presentsClientCertificateAlongsideBearerToken() throws Exception {
        Authority ca = TestCertificateChain.root("Private CA");
        HttpsServer server = startServer(ca, true);
        try (Credentials credentials = new HttpsCredentials(TestCertificateChain.context(ca, "client"),
                HttpCredentials.token("test-token".toCharArray()))) {
            assertThat(get(server, credentials)).isEqualTo(204);
        } finally {
            server.stop(0);
        }
    }

    private static int get(HttpsServer server, Credentials credentials) throws Exception {
        URI uri = URI.create("https://localhost:" + server.getAddress().getPort());
        Duration timeout = Duration.ofSeconds(10);
        try (HttpTransport transport = Transports.http(uri, credentials, timeout)) {
            return transport.send(transport.request().timeout(timeout).build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private static HttpsServer startServer(Authority ca, boolean mutual) throws Exception {
        SSLContext tls = TestCertificateChain.context(ca, "localhost");
        HttpsServer server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls) {
            @Override
            public void configure(HttpsParameters parameters) {
                SSLParameters settings = tls.getDefaultSSLParameters();
                settings.setNeedClientAuth(mutual);
                parameters.setSSLParameters(settings);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                boolean accepted = mutual
                        ? "Bearer test-token".equals(auth) && "CN=client".equals(
                                ((HttpsExchange) exchange).getSSLSession().getPeerPrincipal().getName())
                        : auth == null;
                exchange.sendResponseHeaders(accepted ? 204 : 403, -1);
            }
        });
        server.start();
        return server;
    }
}
