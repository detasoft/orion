package pro.deta.orion.git.sync;

import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientFailure;
import pro.deta.orion.git.client.GitClientTransportException;
import pro.deta.orion.git.client.GitSmartHttpClientTransport;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.ConfigurationScope;
import pro.deta.orion.schema.orion.v2.ConfigurationSecretReference;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
    void configuresGitHubHttpsWithAUsernameAndToken() {
        AtomicReference<GitCredentials> captured = new AtomicReference<>();
        GitHubRemoteProfile profile = new GitHubRemoteProfile(
                REPOSITORY,
                secrets,
                configurer -> {
                    captured.set(configurer);
                    return (service, uri, options) -> {
                        assertThat(uri).isEqualTo(URI.create("https://github.com/acme/project.git"));
                        throw new GitClientTransportException(GitClientFailure.Kind.AUTHENTICATION_FAILED,
                                false, "test authentication");
                    };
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
            assertThat(captured.get().kind()).isEqualTo(GitCredentialKind.PASSWORD);
            assertThat(captured.get().username()).isEqualTo("x-access-token");
        }

        assertThatThrownBy(() -> captured.get().validate(URI.create("https://github.com/acme/project.git")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("fine-grained-token");
    }

    @Test
    void rejectsUnsupportedProviderAndHostBeforeResolvingCredentials() {
        GitHubRemoteProfile profile = new GitHubRemoteProfile(
                REPOSITORY,
                secrets,
                configurer -> {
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
    void usesRotatedCredentialsForTheNextConnection() {
        HttpClient client = mock(HttpClient.class);
        when(client.connectTimeout()).thenReturn(Optional.of(GitClientOptions.defaults().connectTimeout()));
        AtomicReference<String> authorization = new AtomicReference<>();
        when(client.sendAsync(any(), any())).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            authorization.set(request.headers().firstValue("Authorization").orElseThrow());
            return CompletableFuture.failedFuture(new IOException("test transport"));
        });
        GitHubRemoteProfile profile = new GitHubRemoteProfile(REPOSITORY, secrets,
                credentials -> new GitSmartHttpClientTransport(client, credentials, false));
        RepositoryRemote remote = remote(RemoteProvider.GITHUB, "https://github.com/acme/project.git");
        try (GitRemoteGateway first = profile.open(remote)) {
            assertThatThrownBy(first::listHeads).isInstanceOf(GitRemoteException.class);
            assertThat(authorization.getAndSet(null)).isEqualTo(basic("fine-grained-token"));
        }

        current.set(secrets.replace(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "rotated-token".toCharArray()));
        try (GitRemoteGateway second = profile.open(remote)) {
            assertThatThrownBy(second::listHeads).isInstanceOf(GitRemoteException.class);
            assertThat(authorization.get()).isEqualTo(basic("rotated-token"));
        }
        assertThat(resolutions).hasValue(2);
    }

    private static String basic(String token) {
        byte[] value = ("x-access-token:" + token).getBytes(StandardCharsets.UTF_8);
        return "Basic " + Base64.getEncoder().encodeToString(value);
    }

    @Test
    void rejectsAnUnknownOwnerBeforeCreatingTheTransport() {
        GitHubRemoteProfile profile = new GitHubRemoteProfile(RepositoryAddress.parse("other/platform/api"),
                secrets, configurer -> {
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
