package pro.deta.orion.transport.client;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpTransportTest {
    @Test
    void selectsTheTlsTypeForHttpsOnly() {
        try (HttpTransport http = open("http://example.test/repo.git");
             HttpTransport https = open("https://example.test/repo.git")) {
            assertThat(http).isExactlyInstanceOf(HttpTransport.class);
            assertThat(https).isExactlyInstanceOf(HttpsTransport.class);
        }
    }

    @Test
    void refusesToSendAuthorizationToAnotherOrigin() throws Exception {
        try (HttpTransport transport = (HttpTransport) Transports.open(URI.create("https://example.test/repo.git"),
                HttpCredentials.token("secret".toCharArray()), TransportOptions.defaults())) {
            HttpRequest.Builder authorized = transport.request();
            assertThat(authorized.build().headers().firstValue("Authorization")).contains("Bearer secret");
            for (String other : new String[] {
                    "https://other.test/repo.git", "http://example.test:443/repo.git", "https://example.test:8443/repo.git"}) {
                HttpRequest leaked = authorized.copy().uri(URI.create(other)).build();
                assertThatThrownBy(() -> transport.send(leaked, HttpResponse.BodyHandlers.discarding()))
                        .as(other).hasMessage("HTTP request leaves the transport origin");
                assertThatThrownBy(() -> transport.sendAsync(leaked, HttpResponse.BodyHandlers.discarding()))
                        .as(other).hasMessage("HTTP request leaves the transport origin");
            }
        }
    }

    private static HttpTransport open(String uri) {
        return (HttpTransport) Transports.open(URI.create(uri), Credentials.none(), TransportOptions.defaults());
    }
}
