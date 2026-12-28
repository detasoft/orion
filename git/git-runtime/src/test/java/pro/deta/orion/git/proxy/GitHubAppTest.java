package pro.deta.orion.git.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitHubAppTest {
    private static final String URL = "git+https://github.com/team/config.git";

    @Test
    void signsEachInstallationRequestAndUsesTheReturnedTokenAsAnHttpsPassword() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(keys.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";
        BootstrapSecretResolver secrets = new BootstrapSecretResolver(Map.of("APP_KEY", pem));
        GitHubApp app = new GitHubApp(17, 42, "env:APP_KEY", secrets);
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/installations/42/access_tokens", exchange -> {
            try (exchange) {
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                int call = calls.incrementAndGet();
                byte[] body = ("{\"token\":\"test-" + call + "\"}").getBytes(StandardCharsets.UTF_8);
                int status = "POST".equals(exchange.getRequestMethod()) && call <= 2 ? 201 : 403;
                exchange.sendResponseHeaders(status, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            URI api = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
            for (int call = 1; call <= 2; call++) {
                try (GitCredentials credentials = app.authorize(api)) {
                    assertThat(credentials.kind()).isEqualTo(GitCredentialKind.PASSWORD);
                    assertThat(credentials.username()).isEqualTo("x-access-token");
                    assertThat(credentials.copyCharacters()).isEqualTo(("test-" + call).toCharArray());
                }
                assertThat(authorization.get()).startsWith("Bearer ");
                String[] jwt = authorization.get().substring(7).split("\\.");
                assertThat(jwt).hasSize(3);
                Base64.Decoder decoder = Base64.getUrlDecoder();
                ObjectMapper mapper = new ObjectMapper();
                assertThat(mapper.readTree(decoder.decode(jwt[0])).path("alg").asText()).isEqualTo("RS256");
                JsonNode claims = mapper.readTree(decoder.decode(jwt[1]));
                assertThat(claims.path("iss").asText()).isEqualTo("17");
                long now = Instant.now().getEpochSecond();
                assertThat(claims.path("iat").asLong()).isBetween(now - 120, now);
                assertThat(claims.path("exp").asLong()).isBetween(now + 1, now + 600);
                Signature verifier = Signature.getInstance("SHA256withRSA");
                verifier.initVerify(keys.getPublic());
                verifier.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
                assertThat(verifier.verify(decoder.decode(jwt[2]))).isTrue();
            }
            assertThatThrownBy(() -> app.authorize(api)).isInstanceOf(IOException.class)
                    .hasMessage("GitHub App token request failed with HTTP 403");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void limitsInstallationCredentialsToTheConfiguredGitHubConnection() {
        GitAuthorizer original = location(URL, "42", "env:APP_KEY");
        assertThat(original).isEqualTo(location(URL, "42", "env:APP_KEY"))
                .isNotEqualTo(location(URL, "43", "env:APP_KEY"));
        assertThatThrownBy(() -> location("git+https://github.com.example.org/repo", "42", "env:APP_KEY"))
                .hasMessageContaining("requires HTTPS");
        assertThatThrownBy(() -> location("git+http://github.com/team/repo", "42", "env:APP_KEY"))
                .hasMessageContaining("requires HTTPS");
        assertThatThrownBy(() -> location(URL, "42", "inline-key"))
                .hasMessage("GitHub App private key must use env: or file:");
        assertThatThrownBy(() -> location(URL, "0", "env:APP_KEY")).hasMessageContaining("positive");
    }

    private final BootstrapSecretResolver resolver = new BootstrapSecretResolver(Map.of());

    private GitAuthorizer location(String url, String installation, String key) {
        BootstrapSourceConfig config = new BootstrapSourceConfig();
        config.setLocation(url);
        config.setAuth(Map.of("type", "github-app", "appId", "17", "installationId", installation,
                "privateKey", key));
        GitUrl location = GitUrl.parse(GitUrl.parseUri(config.getLocation()), config.selectedRef());
        return GitAuthorizerFactory.bootstrap(location, config, resolver);
    }
}
