package pro.deta.orion.git.sync;

import com.sun.net.httpserver.HttpServer;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.GitHubCredentials;
import pro.deta.orion.transport.client.HttpTransport;
import pro.deta.orion.transport.client.TransportOptions;
import pro.deta.orion.transport.client.Transports;
import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.client.GitClientFailure;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.ConfigurationScope;
import pro.deta.orion.schema.orion.v2.ConfigurationSecretReference;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RemoteProvider;
import pro.deta.orion.schema.orion.v2.RemoteRefMapping;
import pro.deta.orion.schema.orion.v2.RemoteRole;
import pro.deta.orion.schema.orion.v2.RemoteTrigger;
import pro.deta.orion.schema.orion.v2.RemoteUpdatePolicy;
import pro.deta.orion.schema.orion.v2.RepositoryRemote;
import pro.deta.orion.schema.orion.v2.RepositoryAddress;
import pro.deta.orion.schema.orion.v2.TeamId;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitHubRemoteProfileTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime runtime = new pro.deta.orion.test.util.OrionTestRuntime();

    private static final RepositoryAddress REPOSITORY = RepositoryAddress.parse("acme/platform/api");
    private final AtomicReference<OrionDocument> current = new AtomicReference<>();
    private final AtomicInteger resolutions = new AtomicInteger();
    private OrionKeyMaterial material;
    private ConfigurationSecrets secrets;

    @BeforeEach
    void configureStoredCredential() throws Exception {
        material = OrionKeyMaterial.open(new KeyMaterialRepository(
                runtime.pkcs12Store("test-password".toCharArray()),
                new KeyMaterialCodec(KeyMaterialOptions.pkcs12("test-password".toCharArray())),
                runtime.events()));
        secrets = new ConfigurationSecrets(() -> {
            resolutions.incrementAndGet();
            return current.get();
        }, material);
        OrionDocument.Repository repository = new OrionDocument.Repository("api", null,
                "refs/heads/main", List.of(), List.of(), List.of(), List.of(),
                        java.util.Optional.empty());
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl()),
                List.of(new OrionDocument.Organization(new OrganizationId("acme"), null, List.of(), List.of(),
                List.of(), List.of(new OrionDocument.Team(new TeamId("platform"), null, List.of(), List.of(),
                List.of(repository))), List.of(), List.of(), List.of(), List.of())));
        current.set(secrets.create(document, ConfigurationScope.repository(REPOSITORY),
                "github-token", "fine-grained-token".toCharArray()));
    }

    @AfterEach
    void closeMaterial() {
        material.close();
    }

    @Test
    void configuresGitHubHttpsWithAUsernameAndToken() throws IOException {
        AtomicReference<GitHubCredentials> captured = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();
        URI unauthorized = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/project.git");
        GitHubRemoteProfile profile = new GitHubRemoteProfile(
                REPOSITORY,
                secrets,
                (uri, credentials) -> {
                    assertThat(uri).isEqualTo(URI.create("https://github.com/acme/project.git"));
                    captured.set(credentials);
                    return GitClientRepository.open(unauthorized, Credentials.none());
                });

        try (GitRemoteGateway connection = profile.open(remote(
                RemoteProvider.GITHUB,
                "https://github.com/acme/project.git"))) {
            assertThatThrownBy(connection::listHeads)
                    .isInstanceOfSatisfying(GitRemoteException.class, failure -> {
                        assertThat(failure.clientKind()).contains(GitClientFailure.Kind.AUTHENTICATION_FAILED);
                        assertThat(failure.retryable()).isFalse();
                    });
            assertThat(resolutions).hasValue(1);
            assertThat(authorization(captured.get(), URI.create("https://github.com/acme/project.git")))
                    .isEqualTo(basic("fine-grained-token"));
        }

        assertThatThrownBy(() -> authorization(captured.get(), URI.create("https://github.com/acme/project.git")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("fine-grained-token");        server.stop(0);
    }

    @Test
    void rejectsUnsupportedProviderAndHostBeforeResolvingCredentials() {
        GitHubRemoteProfile profile = new GitHubRemoteProfile(
                REPOSITORY,
                secrets,
                (uri, credentials) -> {
                    throw new AssertionError("unexpected transport");
                });

        assertThatThrownBy(() -> profile.open(remote(
                RemoteProvider.GENERIC,
                "https://github.com/acme/project.git")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-token");
        assertThatThrownBy(() -> profile.open(remote(
                RemoteProvider.GITHUB,
                "https://example.com/acme/project.git")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-token");
        assertThat(resolutions).hasValue(0);
    }

    @Test
    void usesRotatedCredentialsForTheNextConnection() throws IOException {
        AtomicReference<GitHubCredentials> captured = new AtomicReference<>();
        GitHubRemoteProfile profile = new GitHubRemoteProfile(REPOSITORY, secrets, (uri, credentials) -> {
            captured.set(credentials);
            return GitClientRepository.open(uri, credentials);
        });
        RepositoryRemote remote = remote(RemoteProvider.GITHUB, "https://github.com/acme/project.git");
        try (GitRemoteGateway first = profile.open(remote)) {
            assertThat(authorization(captured.get(), remote.uri())).isEqualTo(basic("fine-grained-token"));
        }

        current.set(secrets.replace(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "rotated-token".toCharArray()));
        try (GitRemoteGateway second = profile.open(remote)) {
            assertThat(authorization(captured.get(), remote.uri())).isEqualTo(basic("rotated-token"));
        }
        assertThat(resolutions).hasValue(2);
    }

    private static String authorization(GitHubCredentials credentials, URI uri) throws IOException {
        try (HttpTransport http = (HttpTransport) Transports.open(uri, credentials, TransportOptions.defaults())) {
            return http.request().build().headers().firstValue("Authorization").orElseThrow();
        }
    }

    private static String basic(String token) {
        byte[] value = ("x-access-token:" + token).getBytes(StandardCharsets.UTF_8);
        return "Basic " + Base64.getEncoder().encodeToString(value);
    }

    @Test
    void rejectsAnUnknownOwnerBeforeCreatingTheTransport() {
        GitHubRemoteProfile profile = new GitHubRemoteProfile(RepositoryAddress.parse("other/platform/api"),
                secrets, (uri, credentials) -> {
                    throw new AssertionError("wrong owner must not create a transport");
                });

        assertThatThrownBy(() -> profile.open(remote(
                RemoteProvider.GITHUB, "https://github.com/acme/project.git")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("fine-grained-token");
    }

    private static RepositoryRemote remote(RemoteProvider provider, String uri) {
        return new RepositoryRemote(
                RemoteAlias.UPSTREAM,
                RemoteRole.PRIMARY,
                provider,
                URI.create(uri),
                new ConfigurationSecretReference(
                        ConfigurationSecretReference.Scope.REPOSITORY,
                        "github-token"),
                Set.of(
                        RemoteTrigger.STARTUP_RECONCILE,
                        RemoteTrigger.LOCAL_REF_UPDATE,
                        RemoteTrigger.PERIODIC_AUDIT,
                        RemoteTrigger.MANUAL_RETRY),
                List.of(RemoteRefMapping.allBranches()),
                RemoteUpdatePolicy.fastForwardOnly());
    }
}
