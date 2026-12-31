package pro.deta.orion.git.client;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.GitHubAppCredentials;
import pro.deta.orion.transport.client.GitHubCredentials;
import pro.deta.orion.transport.client.HttpCredentials;
import pro.deta.orion.transport.client.SshCredentials;
import java.util.Set;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitClientTransportTest {
    @Test
    void selectsHttpBySchemeAndSendsBearerCredentials() throws Exception {
        assertHttpCredentials(HttpCredentials.token("token".toCharArray()), "Bearer token");
    }

    @Test
    void sendsBasicCredentialsIncludingUtf8Characters() throws Exception {
        assertHttpCredentials(HttpCredentials.basic("user", "päss🔑".toCharArray()),
                "Basic dXNlcjpww6Rzc/CflJE=");
    }

    @Test
    void allowsAnonymousHttpWithoutAuthorization() throws Exception {
        assertHttpCredentials(Credentials.none(), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:1/repository.git", "https://127.0.0.1:1/repository.git"})
    void reportsMissingHttpTokenAsAnAuthenticationFailure(URI uri) {
        try (Credentials credentials = HttpCredentials.token(() -> new char[0])) {
            GitClientRepository peer = GitClientRepository.open(uri, credentials);
            assertThatThrownBy(peer::refs).isInstanceOfSatisfying(GitClientException.class, error -> {
                assertThat(error.failure().kind()).isEqualTo(GitClientFailure.Kind.AUTHENTICATION_FAILED);
                assertThat(error.failure().retryable()).isFalse();
            });
        }
    }

    @Test
    void rejectsPrivateKeyForHttpBeforeSendingARequest() throws Exception {
        assertRejectedHttpCredentials(SshCredentials.privateKey("key".toCharArray(), Set.of()),
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void checksProtocolAndGitHubHostBeforeResolvingCredentials() {
        Credentials.Source<char[]> unexpected = () -> {
            throw new AssertionError("Credentials requested before URL validation");
        };
        URI ssh = URI.create("ssh://git@example.org/repo.git");
        URI https = URI.create("https://example.org/repo.git");
        try (Credentials http = HttpCredentials.basic("git", unexpected);
             Credentials password = SshCredentials.password(unexpected, Set.of());
             Credentials app = new GitHubAppCredentials(unexpected)) {
            assertThatThrownBy(() -> GitClientRepository.open(ssh, http))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> GitClientRepository.open(https, password))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> GitClientRepository.open(https, app))
                    .isInstanceOf(IllegalArgumentException.class);
            GitClientRepository.open(ssh, password);
            GitClientRepository.open(URI.create("https://github.com/org/repo.git"), app);
        }
    }

    @Test
    void rejectsGitHubTokenBeforeSendingAPlainHttpRequest() throws Exception {
        assertRejectedHttpCredentials(new GitHubCredentials("token".toCharArray()),
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void restrictsGitHubTokenToGitHubOverHttps() throws Exception {
        try (Credentials credentials = new GitHubCredentials("token".toCharArray())) {
            GitClientTransport.checkCredentials(URI.create("https://github.com/org/repo.git"), credentials);
            assertThatThrownBy(() -> GitClientTransport.checkCredentials(
                    URI.create("https://example.org/org/repo.git"), credentials))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "user:name", "user\nname", "user\rname"})
    void rejectsInvalidBasicUsernameBeforeSendingARequest(String username) throws Exception {
        assertThatThrownBy(() -> HttpCredentials.basic(username, "pw".toCharArray()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertRejectedHttpCredentials(
            Credentials credentials, GitClientFailure.Kind expected) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository.git", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try (credentials) {
            GitClientTransport transport = new GitSmartHttpClientTransport(credentials, true);
            assertThatThrownBy(() -> transport.open(GitClientService.UPLOAD_PACK,
                    uri(server), GitClientOptions.defaults()))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(expected);
            assertThat(requests).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reportsInvalidDaemonPortAsAGitFailure() {
        GitClientRepository peer = GitClientRepository.open(
                URI.create("git://127.0.0.1:65536/repository.git"), Credentials.none());
        assertThatThrownBy(peer::refs).isInstanceOfSatisfying(GitClientException.class, error -> {
            assertThat(error.failure().kind()).isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
            assertThat(error.failure().retryable()).isFalse();
        });
    }

    @Test
    void rejectsUnknownOrMissingScheme() {
        for (String location : new String[]{"ftp://example.test/repository.git", "repository.git"}) {
            assertThatThrownBy(() -> GitTransportScheme.from(URI.create(location)))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///repository.git", "git://127.0.0.1:1/repository.git"})
    void rejectsCredentialsForFileAndGitWhenOpening(URI uri) {
        try (Credentials password = HttpCredentials.basic("user", "secret".toCharArray())) {
            assertThatThrownBy(() -> GitClientRepository.open(uri, password))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Credentials do not support this address");
        }

        Credentials closed = Credentials.none();
        GitClientRepository peer = GitClientRepository.open(uri, closed);
        closed.close();
        assertThatThrownBy(peer::refs)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Credentials are closed");
    }

    private static void assertHttpCredentials(
            Credentials credentials, String expected) throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository.git", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try (credentials) {
            GitClientResult<GitRemoteAdvertisement> result = GitClientRepository.open(uri(server), credentials)
                    .discover(GitClientService.UPLOAD_PACK);
            assertThat(result).isInstanceOf(GitClientResult.Failed.class);
            assertThat(((GitClientResult.Failed<GitRemoteAdvertisement>) result).failure().kind())
                    .isEqualTo(GitClientFailure.Kind.AUTHENTICATION_FAILED);
            assertThat(authorization.get()).isEqualTo(expected);
        } finally {
            server.stop(0);
        }
    }

    private static URI uri(HttpServer server) {
        return URI.create("HTTP://127.0.0.1:" + server.getAddress().getPort() + "/repository.git");
    }
}
