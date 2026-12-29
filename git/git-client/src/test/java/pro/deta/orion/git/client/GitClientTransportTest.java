package pro.deta.orion.git.client;

import java.util.Set;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitClientTransportTest {
    @Test
    void selectsHttpBySchemeAndSendsBearerCredentials() throws Exception {
        assertHttpCredentials(GitCredentialKind.TOKEN, "", "token", "Bearer token");
    }

    @Test
    void sendsBasicCredentialsIncludingUtf8Characters() throws Exception {
        assertHttpCredentials(GitCredentialKind.PASSWORD, "user", "päss🔑",
                "Basic dXNlcjpww6Rzc/CflJE=");
    }

    @Test
    void allowsAnonymousHttpWithoutAuthorization() throws Exception {
        assertHttpCredentials(GitCredentialKind.NONE, "", "", null);
    }

    @Test
    void rejectsPrivateKeyForHttpBeforeSendingARequest() throws Exception {
        assertRejectedHttpCredentials(new GitCredentials(GitCredentialKind.PRIVATE_KEY, "", "key".toCharArray()),
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void rejectsGitHubTokenBeforeSendingAPlainHttpRequest() throws Exception {
        assertRejectedHttpCredentials(new GitHubGitCredentials("token".toCharArray()),
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void restrictsGitHubTokenToGitHubOverHttps() throws Exception {
        try (GitCredentials credentials = new GitHubGitCredentials("token".toCharArray())) {
            credentials.validateHttp(URI.create("https://github.com/org/repo.git"));
            assertThatThrownBy(() -> credentials.validateHttp(URI.create("https://example.org/org/repo.git")))
                    .isInstanceOf(GitClientTransportException.class)
                    .extracting(error -> ((GitClientTransportException) error).kind())
                    .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "user:name", "user\nname", "user\rname"})
    void rejectsInvalidBasicUsernameBeforeSendingARequest(String username) throws Exception {
        assertRejectedHttpCredentials(new GitCredentials(GitCredentialKind.PASSWORD, username, "pw".toCharArray()),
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
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.HTTP, null, credentials, Set.of());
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
        GitCredentials password = new GitCredentials(GitCredentialKind.PASSWORD, "user", "secret".toCharArray());
        GitClientTransport withPassword = GitClientTransport.forScheme(scheme, null, password, Set.of());
        assertThatThrownBy(() -> withPassword.open(GitClientService.UPLOAD_PACK, uri, GitClientOptions.defaults()))
                .isInstanceOf(GitClientTransportException.class)
                .hasMessage("Credential kind is not supported by the selected Git transport");

        GitCredentials closed = GitCredentials.none();
        GitClientTransport withClosed = GitClientTransport.forScheme(scheme, null, closed, Set.of());
        closed.close();
        assertThatThrownBy(() -> withClosed.open(GitClientService.UPLOAD_PACK, uri, GitClientOptions.defaults()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Git credentials are closed");
    }

    private static void assertHttpCredentials(
            GitCredentialKind kind, String username, String secret, String expected) throws Exception {
        AtomicReference<String> authorization = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository.git", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        try (GitCredentials credentials = new GitCredentials(kind, username, secret.toCharArray())) {
            GitClientTransport transport = GitClientTransport.forScheme(GitTransportScheme.HTTP, null, credentials, Set.of());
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
