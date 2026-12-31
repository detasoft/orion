package pro.deta.orion.transport.client;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.time.Duration;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpTransportTest {
    @Test
    void rejectsClosedTlsCredentialsEvenWithoutHttpAuthentication() throws Exception {
        HttpsCredentials tls = new HttpsCredentials(SSLContext.getDefault());
        URI uri = URI.create("https://127.0.0.1:1");
        try (HttpTransport transport = Transports.http(uri, tls, Duration.ofSeconds(5))) {
            HttpRequest request = HttpRequest.newBuilder(uri).build();
            tls.close();
            assertThatThrownBy(transport::request).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> transport.send(request, HttpResponse.BodyHandlers.discarding()))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> transport.sendAsync(request, HttpResponse.BodyHandlers.discarding()))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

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
        try (HttpTransport transport = Transports.http(URI.create("https://example.test/repo.git"),
                HttpCredentials.token("secret".toCharArray()), Duration.ofSeconds(30))) {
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
        return Transports.http(URI.create(uri), Credentials.none(), Duration.ofSeconds(30));
    }
}
