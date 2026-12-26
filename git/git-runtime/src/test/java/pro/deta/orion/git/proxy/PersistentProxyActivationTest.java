package pro.deta.orion.git.proxy;

import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.test.integration.git.FileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcRevision;

import pro.deta.orion.keymaterial.KeyMaterialOperation;

import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import pro.deta.orion.util.VcChangeAuthor;

import pro.deta.orion.util.VcChangeDescription;
import java.util.Set;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;

import pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitUploadPackClient;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.util.Result;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PersistentProxyActivationTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void movedBootstrapSourceKeepsYamlConnectionUntilConfigurationIsReconciled() throws Exception {
        try (Fixture fixture = new Fixture()) {
            NativeGitRepositoryFactory factory = fixture.provider();
            String name = factory.prepareProvisional("material", fixture.source());
            fixture.adopt(factory);
            GitProxyBinding actual = fixture.current.get().system().proxies().getFirst();
            GitProxyBinding old = new GitProxyBinding(actual.alias(),
                new GitProxyBinding.Direct(URI.create(actual.upstream(fixture.current.get().system()) + "/old"),
                        actual.credentialKind(fixture.current.get().system()),
                        actual.secret(fixture.current.get().system()), actual.username(fixture.current.get().system())), actual.ref());
            fixture.current.set(withProxies(fixture.current.get(), List.of(old)));
            fixture.unavailable.set(old.upstream(fixture.current.get().system()));
            assertThat(factory.adoptProvisional(fixture.current.get(), fixture.secrets))
                    .isSameAs(fixture.current.get());

            factory.activate(fixture.current::get, fixture.secrets);
            factory.provider().openForRead(name).valueOrFailure("bootstrap source");
            factory.provider().openForRead(old.publicRepositoryName()).valueOrFailure("bootstrap proxy");
            assertThat(factory.retry(old.alias(), fixture.current::get, fixture.secrets).isFailure()).isFalse();
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            assertThat(fixture.current.get().system().proxies()).containsExactly(old);
            assertThat(factory.syncObservation(old, fixture.current.get().system()).status())
                    .isEqualTo(NativeGitRepositoryFactory.SyncStatus.SUCCESS);

            factory.provider().close();

            assertThat(factory.bootstrapRepositoryName("material")).isEmpty();
            assertThat(factory.syncObservation(old, fixture.current.get().system()).status())
                    .isEqualTo(NativeGitRepositoryFactory.SyncStatus.NOT_CHECKED);
        }
    }

    @Test
    void ordinaryProxyCannotInheritTrustFromARelocatedBootstrapConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            NativeGitRepositoryFactory provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            fixture.adopt(provider);
            GitProxyBinding actual = fixture.current.get().system().proxies().getFirst();
            GitProxyBinding previous = new GitProxyBinding(actual.alias(),
                new GitProxyBinding.Direct(URI.create(actual.upstream(fixture.current.get().system()) + "/old"),
                        actual.credentialKind(fixture.current.get().system()),
                        actual.secret(fixture.current.get().system()), actual.username(fixture.current.get().system())), actual.ref());
            GitProxyBinding ordinary = new GitProxyBinding(new RemoteAlias("other"),
                new GitProxyBinding.Direct(actual.upstream(fixture.current.get().system()),
                        actual.credentialKind(fixture.current.get().system()),
                        actual.secret(fixture.current.get().system()), actual.username(fixture.current.get().system())), actual.ref());
            fixture.current.set(withProxies(fixture.current.get(), List.of(previous, ordinary)));
            assertThatThrownBy(() -> provider.activate(fixture.current::get, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("same bootstrap repository");
            assertThat(provider.provider().openForRead(name).isFailure()).isFalse();
        }
    }

    @Test
    void retainedHandlesUseStoredCredentialsAndPickUpRotationOnTheNextConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            var retained = provider.provider().openForWrite(name).valueOrFailure("proxy");
            fixture.adopt(provider);
            fixture.rotate("stored-token");

            provider.activate(fixture.current::get, fixture.secrets);
            fixture.authorization.clear();
            FileTestSupport.initialize(retained, "main");
            try (GitFileAccess fileAccess = retained.ref("main").open()) {
                fileAccess.entry("orion.xml").write(new byte[] {1});
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "save"));
                retained.ref("main").update(fileAccess.baseRevision(), commit);
            }

            assertThat(fixture.authorization).containsExactly("Bearer stored-token", "Bearer stored-token");

            fixture.rotate("rotated-token");
            provider.provider().openForRead(name.replace("/", "%2F")).valueOrFailure("same cache");
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer rotated-token");
            assertThat(retained.name()).isEqualTo(name);
            assertThat(provider.provider().repositoryNames()).doesNotContain(name);
            assertThat(provider.provider().isPublicRepositoryName(name)).isFalse();
        }
    }

    @Test
    void reloadUsesCredentialMetadataAndValueFromOneSnapshot() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            fixture.adopt(provider);
            provider.activate(fixture.current::get, fixture.secrets);
            OrionDocument changed = fixture.secrets.createSystem(fixture.current.get(), "basic", "password".toCharArray());
            GitProxyBinding previous = changed.system().proxies().getFirst();
            GitProxyBinding basic = new GitProxyBinding(previous.alias(),
                new GitProxyBinding.Direct(previous.upstream(fixture.current.get().system()),
                        GitCredentialKind.PASSWORD, Optional.of("basic"), Optional.of("user")), previous.ref());
            fixture.current.set(withProxies(changed, List.of(basic)));

            provider.provider().openForRead(name).valueOrFailure("reloaded proxy");

            assertThat(fixture.authorization.getLast()).isEqualTo("Basic dXNlcjpwYXNzd29yZA==");
        }
    }

    @Test
    void reassigningAnAliasCannotRedirectAnAlreadyResolvedSource() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            fixture.adopt(provider);
            provider.activate(fixture.current::get, fixture.secrets);
            GitProxyBinding previous = fixture.current.get().system().proxies().getFirst();
            GitProxyBinding redirected = new GitProxyBinding(previous.alias(),
                new GitProxyBinding.Direct(URI.create(previous.upstream(fixture.current.get()
                        .system()) + "/other"), previous.credentialKind(fixture.current.get().system()),
                        previous.secret(fixture.current.get().system()),
                        previous.username(fixture.current.get().system())), previous.ref());
            fixture.current.set(withProxies(fixture.current.get(), List.of(redirected)));
            fixture.authorization.clear();

            assertThatThrownBy(() -> provider.provider().openForRead(name))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("persistent binding lookup");
            assertThat(fixture.authorization).isEmpty();
        }
    }

    @Test
    void failedCandidateRefreshDoesNotExposeAnyNewCacheOrSwitchExistingCredentials() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            fixture.adopt(provider);
            fixture.rotate("stored-token");
            GitProxyBinding first = fixture.current.get().system().proxies().getFirst();
            GitProxyBinding unavailable = new GitProxyBinding(new RemoteAlias("second"),
                new GitProxyBinding.Direct(URI.create(first.upstream(fixture.current.get()
                        .system()) + "/unavailable"), first.credentialKind(fixture.current.get().system()),
                        first.secret(fixture.current.get().system()), first.username(fixture.current.get().system())), first.ref());
            fixture.current.set(withProxies(fixture.current.get(), List.of(first, unavailable)));
            fixture.unavailable.set(unavailable.upstream(fixture.current.get().system()));

            assertThatThrownBy(() -> provider.activate(fixture.current::get, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("upstream synchronization");

            provider.provider().openForRead(name).valueOrFailure("provisional source after failed activation");
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            String failedCache = BootstrapGitLocation.persistent(unavailable, fixture.current.get().system()).proxyName();
            assertThat(provider.provider().openForRead(failedCache)).isInstanceOf(Result.Failure.class);
            assertThat(provider.provider().isPublicRepositoryName(failedCache)).isFalse();
            assertThat(provider.provider().repositoryNames()).isEmpty();
        }
    }

    @Test
    void rejectsMissingAdoptionAndLeavesProvisionalSourceUsable() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            assertThatThrownBy(() -> provider.activate(fixture.current::get, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("adopted");
            assertThat(provider.provider().openForRead(name)).isInstanceOf(Result.Success.class);
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            assertThat(provider.provider().isPublicRepositoryName(name)).isFalse();
        }
    }

    @Test
    void invalidCredentialPreventsTheWholeActivationAndDoesNotFallBackAfterRotation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            fixture.adopt(provider);
            OrionDocument valid = fixture.current.get();
            var invalid = new ConfigurationSecret("material-credential", "invalid-envelope");
            fixture.current.set(new OrionDocument(new OrionDocument.SystemConfiguration(
                    valid.system().accessControl(), valid.system().https(), List.of(invalid),
                    valid.system().proxies(), valid.system().connections(),
                    valid.system().oidcProviders(), valid.system().invitations()), valid.organizations()));

            assertThatThrownBy(() -> provider.activate(fixture.current::get, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("invalid-envelope");
            provider.provider().openForRead(name).valueOrFailure("provisional source");
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            OrionDocument corrupt = fixture.current.get();
            fixture.current.set(valid);
            provider.activate(fixture.current::get, fixture.secrets);
            fixture.current.set(corrupt);
            fixture.authorization.clear();

            assertThatThrownBy(() -> provider.provider().openForRead(name))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("invalid-envelope");
            assertThat(fixture.authorization).isEmpty();
        }
    }

    @Test
    void failedActivationKeepsThePreviouslyActiveBindingSet() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            fixture.adopt(provider);
            provider.activate(fixture.current::get, fixture.secrets);
            OrionDocument invalid = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                    Optional.empty(), List.of(new ConfigurationSecret("broken", "invalid-envelope")), List.of(), List.of(),
                    List.of(), List.of()),
                    List.of());

            assertThatThrownBy(() -> provider.activate(() -> invalid, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(provider.provider().openForRead(name)).isInstanceOf(Result.Success.class);
        }
    }

    @Test
    void removingAnActiveBindingRevokesRetainedHandlesAndKeepsItsCachePrivate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = provider.prepareProvisional("material", fixture.source());
            var retained = provider.provider().openForWrite(name).valueOrFailure("proxy");
            fixture.adopt(provider);
            provider.activate(fixture.current::get, fixture.secrets);
            ObjectId id = retained.eventSource().writeObject(GitObjectType.BLOB, new byte[]{7});
            try (GitReader reader = retained.openReader()) {
                fixture.current.set(withProxies(fixture.current.get(), List.of()));
                provider.activate(fixture.current::get, fixture.secrets);
                assertThat(reader.<Integer>read(id, (type, size, base, input) ->
                        input.readUnsignedByte())).contains(7);
            }

            assertThat(provider.provider().openForRead(name)).isInstanceOf(Result.Failure.class);
            assertThatThrownBy(retained::refs).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(retained::openReader).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(retained::newPack).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(
                            () -> {
                                FileTestSupport.initialize(retained, "main");
                                try (GitFileAccess fileAccess =
                                        retained.ref("main").open()) {
                                    fileAccess.entry("file").write(new byte[] {1});
                                    VcRevision.Stored commit = fileAccess.commit(
                                            new VcChangeDescription(
                                                    VcChangeAuthor.EMPTY, "save"));
                                    retained.ref("main").update(fileAccess.baseRevision(), commit);
                                }
                            })
                    .isInstanceOf(IllegalStateException.class);
            assertThat(provider.provider().repositoryNames()).doesNotContain(name);
            assertThat(provider.provider().isPublicRepositoryName(name)).isFalse();
        }
    }

    private static OrionDocument withProxies(OrionDocument document, List<GitProxyBinding> bindings) {
        return new OrionDocument(new OrionDocument.SystemConfiguration(document.system().accessControl(),
                document.system().https(), document.system().secrets(), bindings,
                        document.system().connections(),
                document.system().oidcProviders(), document.system().invitations()), document.organizations());
    }

    private final class Fixture implements AutoCloseable {
        final HttpServer server;
        final OrionKeyMaterial material;
        final List<String> authorization = new CopyOnWriteArrayList<>();
        final AtomicReference<URI> unavailable = new AtomicReference<>();
        final AtomicReference<OrionDocument> current = new AtomicReference<>(
                OrionDocument.withAccessControl(new AccessControl()));
        final ConfigurationSecrets secrets;

        Fixture() throws Exception {
            var signing = new KeyMaterialId("signing", 1);
            try (var options = KeyMaterialOptions.pkcs12("password".toCharArray())) {
                material = OrionKeyMaterial.open(new KeyMaterialRepository(
                        testRuntime.pkcs12Store("password".toCharArray()),
                        new KeyMaterialCodec(options),
                        testRuntime.unstartedEvents()));
                try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                    modification.generateKey(signing.alias(), Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
            }
            secrets = new ConfigurationSecrets(current::get, material);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/repository.git", exchange -> {
                authorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
            });
            server.start();
        }

        BootstrapSourceConfig source() {
            var source = new BootstrapSourceConfig();
            source.setLocation("git+http://127.0.0.1:" + server.getAddress().getPort() + "/repository.git");
            source.setRef("main");
            source.setPath("orion.xml");
            source.setAuth(Map.of("credentialKind", "token", "credential", "env:TOKEN"));
            return source;
        }

        NativeGitRepositoryFactory provider() {
            return new NativeGitRepositoryFactory(NativeGitRepositoryBackend.inMemory(testRuntime.events()),
                    new BootstrapSecretResolver(Map.of("TOKEN", "external-token")),
                    (location, transport, repository) -> {
                        if (location.remoteUri().equals(unavailable.get())) {
                            throw new IllegalStateException("Upstream unavailable");
                        }
                        new GitUploadPackClient(transport).discover(location.remoteUri(), GitClientOptions.defaults());
                    },
                    (location, transport, repository, received, updates, atomic) -> {
                        new GitUploadPackClient(transport).discover(location.remoteUri(), GitClientOptions.defaults());
                        return java.util.Collections.nCopies(updates.size(), true);
                    });
        }

        void adopt(NativeGitRepositoryFactory provider) {
            current.set(provider.adoptProvisional(current.get(), secrets));
        }

        void rotate(String token) {
            current.set(secrets.replaceSystem(current.get(), "material-credential", token.toCharArray()));
        }

        @Override
        public void close() {
            server.stop(0);
            material.close();
        }
    }
}
