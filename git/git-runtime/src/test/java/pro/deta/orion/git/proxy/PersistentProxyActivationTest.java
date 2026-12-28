package pro.deta.orion.git.proxy;

import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;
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

import pro.deta.orion.git.nativestorage.GitStorage;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.client.GitClientService;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PersistentProxyActivationTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void sameUpstreamKeepsIndependentYamlAndXmlCredentials() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ProxyFixture factory = fixture.provider();
            String name = fixture.prepareMaterial(factory);
            fixture.configureProxy();
            factory.proxies.activate(fixture::revision, fixture.secrets);
            assertThat(fixture.authorization).containsExactly("Bearer external-token", "Bearer stored-token");
            var internal = factory.find(name);
            var external = factory.find("proxy/system/material");
            assertThat(internal.eventSource()).isNotSameAs(external.eventSource());
            fixture.authorization.clear();
            fixture.rotate("updated-token");
            factory.proxies.activate(fixture::revision, fixture.secrets);
            factory.repositories.find(name).valueOrFailure("private material");
            assertThat(fixture.authorization).containsExactly("Bearer updated-token", "Bearer external-token");

            fixture.current.set(withProxies(fixture.current.get(), List.of()));
            factory.proxies.activate(fixture::revision, fixture.secrets);
            assertThatThrownBy(external::refs).isInstanceOf(IllegalStateException.class);
            assertThat(factory.find(name)).isSameAs(internal);
            factory.repositories.close();
            factory.bootstrap.close();
            assertThatThrownBy(internal::refs).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void rotatingCredentialsReplacesTheProxyAndKeepsItsCache() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            fixture.configureProxy();
            provider.proxies.activate(fixture::revision, fixture.secrets);
            String name = "proxy/system/material";
            var retained = provider.find(name);
            fixture.rotate("rotated-token");
            provider.proxies.activate(fixture::revision, fixture.secrets);
            var replacement = provider.find(name);
            assertThat(replacement.eventSource()).isSameAs(retained.eventSource());
            assertThatThrownBy(retained::refs).isInstanceOf(IllegalStateException.class);
            fixture.authorization.clear();
            FileTestSupport.initialize(replacement, "main");
            try (GitFileAccess fileAccess = replacement.ref("main").open()) {
                fileAccess.entry("orion.xml").write(new byte[] {1});
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "save"));
                replacement.ref("main").update(fileAccess.baseRevision(), commit);
            }

            assertThat(fixture.authorization).containsExactly("Bearer rotated-token", "Bearer rotated-token");
            assertThat(replacement.name()).isEqualTo(name);
            assertThat(provider.repositories.registeredNames()).doesNotContain(name);
            assertThat(provider.repositories.isPublicRepositoryName(name)).isTrue();
        }
    }

    @Test
    void eachTransportUsesOneSnapshotForTheUpstreamAndItsCredential() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.configureProxy();
            OrionDocument first = fixture.current.get();
            GitProxyBinding original = first.system().proxies().getFirst();
            URI nextUri = URI.create(original.upstream(first.system()) + "/other");
            GitProxyBinding replacement = new GitProxyBinding(original.alias(),
                    new GitProxyBinding.Direct(nextUri, GitCredentialKind.TOKEN,
                            Optional.of("next-credential"), Optional.empty()), original.ref());
            OrionDocument second = withProxies(fixture.secrets.createSystem(first,
                    "next-credential", "next-token".toCharArray()), List.of(replacement));
            AtomicInteger reads = new AtomicInteger();
            ConfigurationSecrets secrets = new ConfigurationSecrets(() -> {
                throw new AssertionError("Credentials must use the applied revision");
            }, fixture.material);
            ProxyFixture router = fixture.provider();
            for (OrionDocument snapshot : List.of(first, second)) {
                fixture.current.set(snapshot);
                router.proxies.activate(() -> {
                    reads.incrementAndGet();
                    return fixture.revision();
                }, secrets);
                fixture.authorization.clear();
                reads.set(0);
                router.repositories.find(original.publicRepositoryName()).valueOrFailure("registered proxy");
                assertThat(reads).hasValue(0);
                assertThat(fixture.authorization).containsExactly(
                        snapshot == first ? "Bearer stored-token" : "Bearer next-token");
            }
        }
    }

    @Test
    void reloadUsesCredentialMetadataAndValueFromOneSnapshot() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = "proxy/system/material";
            fixture.configureProxy();
            provider.proxies.activate(fixture::revision, fixture.secrets);
            OrionDocument changed = fixture.secrets.createSystem(fixture.current.get(), "basic", "password".toCharArray());
            GitProxyBinding previous = changed.system().proxies().getFirst();
            GitProxyBinding basic = new GitProxyBinding(previous.alias(),
                new GitProxyBinding.Direct(previous.upstream(fixture.current.get().system()),
                        GitCredentialKind.PASSWORD, Optional.of("basic"), Optional.of("user")), previous.ref());
            fixture.current.set(withProxies(changed, List.of(basic)));
            provider.proxies.activate(fixture::revision, fixture.secrets);

            provider.repositories.find(name).valueOrFailure("reloaded proxy");

            assertThat(fixture.authorization.getLast()).isEqualTo("Basic dXNlcjpwYXNzd29yZA==");
        }
    }

    @Test
    void reassigningAnAliasCannotRedirectAnAlreadyResolvedSource() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = "proxy/system/material";
            fixture.configureProxy();
            provider.proxies.activate(fixture::revision, fixture.secrets);
            GitProxyBinding previous = fixture.current.get().system().proxies().getFirst();
            GitProxyBinding redirected = new GitProxyBinding(previous.alias(),
                new GitProxyBinding.Direct(URI.create(previous.upstream(fixture.current.get()
                        .system()) + "/other"), previous.credentialKind(fixture.current.get().system()),
                        previous.secret(fixture.current.get().system()),
                        previous.username(fixture.current.get().system())), previous.ref());
            var original = provider.find(name);
            fixture.current.set(withProxies(fixture.current.get(), List.of(redirected)));
            provider.proxies.activate(fixture::revision, fixture.secrets);
            fixture.authorization.clear();

            assertThatThrownBy(original::refs).isInstanceOf(IllegalStateException.class);
            assertThat(fixture.authorization).isEmpty();
        }
    }

    @Test
    void failedCandidateRefreshDoesNotExposeAnyNewCacheOrSwitchExistingCredentials() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = fixture.prepareMaterial(provider);
            fixture.configureProxy();
            fixture.rotate("stored-token");
            GitProxyBinding first = fixture.current.get().system().proxies().getFirst();
            GitProxyBinding unavailable = new GitProxyBinding(new RemoteAlias("second"),
                new GitProxyBinding.Direct(URI.create(first.upstream(fixture.current.get()
                        .system()) + "/unavailable"), first.credentialKind(fixture.current.get().system()),
                        first.secret(fixture.current.get().system()), first.username(fixture.current.get().system())), first.ref());
            fixture.current.set(withProxies(fixture.current.get(), List.of(first, unavailable)));
            fixture.unavailable.set(unavailable.upstream(fixture.current.get().system()));

            assertThatThrownBy(() -> provider.proxies.activate(fixture::revision, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("upstream synchronization");

            provider.repositories.find(name).valueOrFailure("YAML source after failed activation");
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            String failedCache = GitRepositoryFactory.proxyName(
                    new GitUrl(fixture.unavailable.get(), unavailable.ref()));
            assertThat(provider.repositories.find(failedCache)).isInstanceOf(Result.Failure.class);
            assertThat(provider.repositories.isPublicRepositoryName(failedCache)).isFalse();
            assertThat(provider.repositories.registeredNames()).isEmpty();
        }
    }

    @Test
    void keepsMaterialPrivateWithoutAnXmlProxy() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = fixture.prepareMaterial(provider);
            provider.proxies.activate(fixture::revision, fixture.secrets);
            assertThat(provider.repositories.isPublicRepositoryName("proxy/system/material")).isFalse();
            assertThat(provider.repositories.find(name)).isInstanceOf(Result.Success.class);
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            assertThat(provider.repositories.isPublicRepositoryName(name)).isTrue();
        }
    }

    @Test
    void invalidCredentialsRejectTheRevisionAndPreserveTheAppliedProxy() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = fixture.prepareMaterial(provider);
            fixture.configureProxy();
            OrionDocument valid = fixture.current.get();
            var invalid = new ConfigurationSecret("material-credential", "invalid-envelope");
            fixture.current.set(new OrionDocument(new OrionDocument.SystemConfiguration(
                    valid.system().accessControl(), valid.system().https(), List.of(invalid),
                    valid.system().proxies(), valid.system().connections(),
                    valid.system().oidcProviders(), valid.system().invitations()), valid.organizations()));

            assertThatThrownBy(() -> provider.proxies.activate(fixture::revision, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("invalid-envelope");
            provider.repositories.find(name).valueOrFailure("YAML source");
            assertThat(fixture.authorization.getLast()).isEqualTo("Bearer external-token");
            OrionDocument corrupt = fixture.current.get();
            fixture.current.set(valid);
            provider.proxies.activate(fixture::revision, fixture.secrets);
            fixture.current.set(corrupt);
            fixture.authorization.clear();

            assertThatThrownBy(() -> provider.proxies.activate(fixture::revision, fixture.secrets))
                    .isInstanceOf(IllegalStateException.class).hasMessageNotContaining("invalid-envelope");
            provider.repositories.find("proxy/system/material").valueOrFailure("last valid revision");
            assertThat(fixture.authorization).containsExactly("Bearer stored-token");
        }
    }

    @Test
    void failedActivationKeepsThePreviouslyActiveBindingSet() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = "proxy/system/material";
            fixture.configureProxy();
            provider.proxies.activate(fixture::revision, fixture.secrets);
            OrionDocument invalid = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                    Optional.empty(), List.of(new ConfigurationSecret("broken", "invalid-envelope")), List.of(), List.of(),
                    List.of(), List.of()),
                    List.of());

            assertThatThrownBy(() -> provider.proxies.activate(() -> new OrionDocumentRevision(
                    Result.of(invalid), new VcRevision.Stored("invalid")), fixture.secrets))
                    .isInstanceOf(IllegalStateException.class);

            assertThat(provider.repositories.find(name)).isInstanceOf(Result.Success.class);
        }
    }

    @Test
    void removingAnActiveBindingRevokesRetainedHandlesAndKeepsItsCachePrivate() throws Exception {
        try (Fixture fixture = new Fixture()) {
            var provider = fixture.provider();
            String name = "proxy/system/material";
            fixture.configureProxy();
            provider.proxies.activate(fixture::revision, fixture.secrets);
            var retained = provider.find(name);
            ObjectId id = retained.eventSource().writeObject(GitObjectType.BLOB, new byte[]{7});
            try (GitReader reader = retained.openReader()) {
                fixture.current.set(withProxies(fixture.current.get(), List.of()));
                provider.proxies.activate(fixture::revision, fixture.secrets);
                assertThat(reader.<Integer>read(id, (type, size, base, input) ->
                        input.readUnsignedByte())).contains(7);
            }

            assertThat(provider.repositories.find(name)).isInstanceOf(Result.Failure.class);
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
            assertThat(provider.repositories.registeredNames()).doesNotContain(name);
            assertThat(provider.repositories.isPublicRepositoryName(name)).isFalse();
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
                    modification.material(signing.alias(), Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA)
                            .generate(2048);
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

        ProxyFixture provider() {
            return new ProxyFixture(GitStorage.inMemory(testRuntime.events()),
                    Map.of("TOKEN", "external-token"),
                    (location, transport, repository) -> {
                        if (location.remoteUri().equals(unavailable.get())) {
                            throw new IllegalStateException("Upstream unavailable");
                        }
                        new GitClientRepository(location.remoteUri(), transport, GitClientOptions.defaults())
                        .discover(GitClientService.UPLOAD_PACK);
                    },
                    (location, transport, repository, received, updates, atomic) -> {
                        new GitClientRepository(location.remoteUri(), transport, GitClientOptions.defaults())
                        .discover(GitClientService.UPLOAD_PACK);
                        return java.util.Collections.nCopies(updates.size(), true);
                    });
        }

        String prepareMaterial(ProxyFixture factory) {
            factory.bootstrap.initializeBootstrap(BootstrapSource.MATERIAL, source(), factory.repositories).orElseThrow();
            return "bootstrap-material-set";
        }

        OrionDocumentRevision revision() {
            OrionDocument document = current.get();
            return new OrionDocumentRevision(Result.of(document), new VcRevision.Stored("r" + document.hashCode()));
        }

        void configureProxy() {
            OrionDocument document = secrets.createSystem(current.get(), "material-credential",
                    "stored-token".toCharArray());
            BootstrapSourceConfig source = source();
            GitUrl url = GitUrl.parse(GitUrl.parseUri(source.getLocation()), source.selectedRef());
            GitProxyBinding binding = new GitProxyBinding(new RemoteAlias("material"),
                    new GitProxyBinding.Direct(url.remoteUri(),
                            GitCredentialKind.TOKEN, Optional.of("material-credential"), Optional.empty()), "main");
            current.set(withProxies(document, List.of(binding)));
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
