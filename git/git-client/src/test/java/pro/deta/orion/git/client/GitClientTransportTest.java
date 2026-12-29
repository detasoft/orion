package pro.deta.orion.git.client;

import java.util.Set;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
        assertHttpCredentials(HttpGitCredentials.token("token".toCharArray()), "Bearer token");
    }

    @Test
    void sendsBasicCredentialsIncludingUtf8Characters() throws Exception {
        assertHttpCredentials(HttpGitCredentials.basic("user", "päss🔑".toCharArray()),
                "Basic dXNlcjpww6Rzc/CflJE=");
    }

    @Test
    void allowsAnonymousHttpWithoutAuthorization() throws Exception {
        assertHttpCredentials(GitCredentials.none(), null);
    }

    @Test
    void rejectsPrivateKeyForHttpBeforeSendingARequest() throws Exception {
        assertRejectedHttpCredentials(SshGitCredentials.privateKey("key".toCharArray(), Set.of()),
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void checksProtocolAndGitHubHostBeforeResolvingCredentials() {
        GitCredentials.Source<char[]> unexpected = () -> {
            throw new AssertionError("Credentials requested before URL validation");
        };
        URI ssh = URI.create("ssh://git@example.org/repo.git");
        URI https = URI.create("https://example.org/repo.git");
        try (GitCredentials http = HttpGitCredentials.basic("git", unexpected);
             GitCredentials password = SshGitCredentials.password(unexpected, Set.of());
             GitCredentials app = new GitHubAppGitCredentials(unexpected)) {
            assertThatThrownBy(() -> http.validate(ssh)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> password.validate(https)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> app.validate(https)).isInstanceOf(IllegalArgumentException.class);
            app.validate(URI.create("https://github.com/org/repo.git"));
        }
    }

    @Test
    void rejectsGitHubTokenBeforeSendingAPlainHttpRequest() throws Exception {
        assertRejectedHttpCredentials(new GitHubGitCredentials("token".toCharArray()),
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void restrictsGitHubTokenToGitHubOverHttps() throws Exception {
        try (GitCredentials credentials = new GitHubGitCredentials("token".toCharArray())) {
            credentials.validateFor(URI.create("https://github.com/org/repo.git"));
            assertThatThrownBy(() -> credentials.validateFor(URI.create("https://example.org/org/repo.git")))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "user:name", "user\nname", "user\rname"})
    void rejectsInvalidBasicUsernameBeforeSendingARequest(String username) throws Exception {
        assertRejectedHttpCredentials(HttpGitCredentials.basic(username, "pw".toCharArray()),
                GitClientFailure.Kind.AUTHENTICATION_FAILED);
    }

    private static void assertRejectedHttpCredentials(
            GitCredentials credentials, GitClientFailure.Kind expected) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository.git", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try (credentials) {
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.HTTP, null, credentials);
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
    void rejectsUnknownOrMissingScheme() {
        for (String location : new String[]{"ftp://example.test/repository.git", "repository.git"}) {
            assertThatThrownBy(() -> GitTransportScheme.from(URI.create(location)))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @ParameterizedTest
    @CsvSource({"FILE, file:///repository.git", "GIT, git://127.0.0.1:1/repository.git"})
    void rejectsCredentialsForFileAndGitWhenOpening(GitTransportScheme scheme, URI uri) {
        GitCredentials password = HttpGitCredentials.basic("user", "secret".toCharArray());
        GitClientTransport withPassword = GitClientTransport.forScheme(scheme, null, password);
        assertThatThrownBy(() -> withPassword.open(GitClientService.UPLOAD_PACK, uri, GitClientOptions.defaults()))
                .isInstanceOf(GitClientTransportException.class)
                .hasMessage("Credential kind is not supported by the selected Git transport")
                .extracting(error -> ((GitClientTransportException) error).kind())
                .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);

        GitCredentials closed = GitCredentials.none();
        GitClientTransport withClosed = GitClientTransport.forScheme(scheme, null, closed);
        closed.close();
        assertThatThrownBy(() -> withClosed.open(GitClientService.UPLOAD_PACK, uri, GitClientOptions.defaults()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Git credentials are closed");
    }

    private static void assertHttpCredentials(
            GitCredentials credentials, String expected) throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository.git", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try (credentials) {
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.HTTP, null, credentials);
            GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                    uri(server), transport, GitClientOptions.defaults())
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
