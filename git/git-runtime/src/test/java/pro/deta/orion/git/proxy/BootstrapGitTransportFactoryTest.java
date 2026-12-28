package pro.deta.orion.git.proxy;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.client.GitClientService;
import pro.deta.orion.git.client.GitClientResult;
import pro.deta.orion.git.client.GitUploadPackClient;
import pro.deta.orion.git.client.GitRemoteAdvertisement;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BootstrapGitTransportFactoryTest {
    @Test
    void requiresTheGitHubAppKeyBeforeOpeningTheTransport() {
        BootstrapSourceConfig source = location("git+https://github.com/example/repository.git",
                Map.of("type", "github-app", "appId", "42", "installationId", "123",
                        "privateKey", "env:APP_KEY"));
        GitUrl location = url(source);
        BootstrapGitTransportFactory factory = transportFactory(location, source,
                Map.of());

        assertThatThrownBy(() -> factory.withTransport(location, (selected, transport) -> {
            throw new AssertionError("The transport must not open without a key");
        })).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("GitHub App private key environment variable is not set");
    }

    @Test
    void sendsUtf8BasicCredentialsWithoutChangingTheirContent() throws Exception {
        assertHttpAuthorization("password", Map.of("credentialUsername", "user"), "päss🔑",
                "Basic " + Base64.getEncoder().encodeToString("user:päss🔑".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void closesCredentialsAfterOperationReturns() throws Exception {
        assertCredentialsClosed(false);
    }

    @Test
    void closesCredentialsWhenOperationThrows() throws Exception {
        assertCredentialsClosed(true);
    }

    private static void assertCredentialsClosed(boolean failOperation) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository.git", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/repository.git");
            BootstrapSourceConfig source = httpLocation(
                    uri, "password", Map.of("credentialUsername", "orion"));
            GitUrl location = url(source);
            BootstrapGitTransportFactory factory = transportFactory(location, source,
                    Map.of("GIT_CREDENTIAL", "password"));
            AtomicReference<GitClientTransport> retained = new AtomicReference<>();
            IOException failure = new IOException("operation failed");
            BootstrapGitTransportFactory.TransportOperation<Void> operation = (selected, transport) -> {
                retained.set(transport);
                assertThat(new GitUploadPackClient(transport).discover(uri, GitClientOptions.defaults()))
                        .isInstanceOf(GitClientResult.Failed.class);
                if (failOperation) {
                    throw failure;
                }
                return null;
            };
            if (failOperation) {
                assertThatThrownBy(() -> factory.withTransport(location, operation)).isSameAs(failure);
            } else {
                factory.withTransport(location, operation);
            }
            assertThat(requests).hasValue(1);
            assertThatThrownBy(() -> retained.get().open(
                    GitClientService.UPLOAD_PACK, uri, GitClientOptions.defaults()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Git credentials are closed");
            assertThat(requests).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsBearerCredentialOnSmartHttpDiscovery() throws Exception {
        assertHttpAuthorization(
                "token",
                Map.of(),
                "token-value",
                "Bearer token-value");
    }

    @Test
    void sendsBasicCredentialOnSmartHttpDiscovery() throws Exception {
        assertHttpAuthorization(
                "password",
                Map.of("credentialUsername", "orion"),
                "password-value",
                "Basic b3Jpb246cGFzc3dvcmQtdmFsdWU=");
    }

    @Test
    void carriesMultipleConfiguredKeysWithoutReadingAFilesystemTrustStore() throws Exception {
        String first = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEB";
        String second = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgIC";
        BootstrapSourceConfig source = sshLocation("password", "env:SSH_PASSWORD",
                first + "\n" + second + "\n" + first);
        GitUrl location = url(source);
        BootstrapGitTransportFactory factory = transportFactory(location, source,
                Map.of("SSH_PASSWORD", "password-value"));
        factory.withTransport(location, (selected, transport) -> {
            assertThat(factory.knownHosts(selected)).containsExactlyInAnyOrder(first, second);
            return null;
        });
    }

    @Test
    void rejectsMalformedConfiguredKeys() {
        BootstrapSourceConfig source = sshLocation("password", "env:SSH_PASSWORD", "ssh-ed25519 invalid!");
        GitUrl location = url(source);
        assertThatThrownBy(() -> transportFactory(location, source, Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("host key");
    }

    private static void assertHttpAuthorization(
            String credentialKind,
            Map<String, String> extraAuth,
            String credential,
            String expected) throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                0);
        server.createContext("/repository.git", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try {
            URI uri = URI.create("http://127.0.0.1:"
                    + server.getAddress().getPort()
                    + "/repository.git");
            BootstrapSourceConfig source = httpLocation(uri, credentialKind, extraAuth);
            GitUrl location = url(source);
            BootstrapGitTransportFactory factory = transportFactory(location, source,
                    Map.of("GIT_CREDENTIAL", credential));

            GitClientResult<GitRemoteAdvertisement> result = factory.withTransport(
                    location,
                    (selected, transport) -> new GitUploadPackClient(transport).discover(
                            location.remoteUri(),
                            GitClientOptions.defaults()));

            assertThat(result).isInstanceOf(GitClientResult.Failed.class);
            assertThat(authorization).hasValue(expected);
        } finally {
            server.stop(0);
        }
    }

    private static GitUrl url(BootstrapSourceConfig source) {
        return GitUrl.parse(URI.create(source.getLocation()), source.selectedRef());
    }

    private static BootstrapGitTransportFactory transportFactory(GitUrl remote, BootstrapSourceConfig source,
            Map<String, String> environment) {
        return new BootstrapGitTransportFactory(GitAuthorizerFactory.bootstrap(
                remote, source, new BootstrapSecretResolver(environment)));
    }

    private static BootstrapSourceConfig httpLocation(
            URI remote,
            String credentialKind,
            Map<String, String> extraAuth) {
        Map<String, String> auth = new LinkedHashMap<>();
        auth.put("credentialKind", credentialKind);
        auth.put("credential", "env:GIT_CREDENTIAL");
        auth.putAll(extraAuth);
        return location("git+" + remote + "?ref=main", auth);
    }

    private static BootstrapSourceConfig sshLocation(
            String credentialKind,
            String credential,
            String knownHosts) {
        return location(
                "git+ssh://git@example.test/repository.git?ref=main",
                Map.of(
                        "credentialKind", credentialKind,
                        "credential", credential,
                        "knownHosts", knownHosts));
    }

    private static BootstrapSourceConfig location(
            String remote,
            Map<String, String> auth) {
        BootstrapSourceConfig config = new BootstrapSourceConfig();
        config.setLocation(remote);
        config.setPath("orion.xml");
        config.setAuth(auth);
        return config;
    }

}
