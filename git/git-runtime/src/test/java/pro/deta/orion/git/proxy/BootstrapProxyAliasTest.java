package pro.deta.orion.git.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import java.net.URI;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcRevision;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BootstrapProxyAliasTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();
    private final AtomicInteger fetches = new AtomicInteger();
    private final AtomicReference<OrionDocumentRevision> current = new AtomicReference<>();
    private final ConfigurationSecrets secrets = new ConfigurationSecrets(
            () -> current.get().result().valueOrFailure("document"), new OrionKeyMaterial());

    private static BootstrapSourceConfig configurationSource() {
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation("git+file:///configuration.git");
        source.setRef("main");
        source.setPath("orion.xml");
        source.setAuth(Map.of());
        return source;
    }

    @Test
    void closingFactoryRevokesAllFilesSharingOneRemote() {
        ProxyFixture fixture = factory(() -> {});
        BootstrapSourceConfig keys = configurationSource();
        keys.setPath("material.p12");
        GitFile config = fixture.bootstrap.initializeBootstrap("configuration", configurationSource()).orElseThrow();
        GitFile material = fixture.bootstrap.initializeBootstrap("material", keys).orElseThrow();
        GitFile reopened = fixture.bootstrap.initializeBootstrap("material", keys).orElseThrow();
        NativeGitRepository first = fixture.repositories.registered(RepositoryName.BOOTSTRAP_CONFIG).orElseThrow();
        NativeGitRepository second = fixture.repositories.registered(RepositoryName.BOOTSTRAP_MATERIAL_SET)
                .orElseThrow();
        assertThat(first).isNotSameAs(second);
        assertThat(first.repositoryId()).isEqualTo(second.repositoryId());
        int beforeClose = fetches.get();

        fixture.bootstrap.close();

        for (GitFile file : List.of(config, material, reopened)) {
            assertThatThrownBy(file::revision).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Proxy binding is unavailable");
        }
        assertThat(fetches).hasValue(beforeClose);
    }

    @Test
    void aliasReportsFirstBootstrapFetchWithoutRefreshing() {
        ProxyFixture factory = factory(() -> {});
        factory.bootstrap.initializeBootstrap("configuration", configurationSource()).orElseThrow();
        GitProxyBinding alias = new GitProxyBinding(new RemoteAlias("bootstrap"),
                new GitProxyBinding.Bootstrap(), null);
        current.set(revision("r1", List.of(alias)));

        factory.proxies.activate(current::get, secrets);

        assertThat(factory.proxies.syncObservation(alias).status())
                .isEqualTo(GitProxyConfiguration.SyncStatus.SUCCESS);
        assertThat(fetches).hasValue(1);
    }

    @Test
    void removingAliasRevokesOnlyPublicAccessAndKeepsTheOriginalFile() {
        ProxyFixture factory = factory(() -> {});
        BootstrapSourceConfig source = configurationSource();
        GitFile file = factory.bootstrap.initializeBootstrap("configuration", source).orElseThrow();
        factory.bootstrap.initializeBootstrap("material", source);
        assertThat(fetches).hasValue(2);
        assertThat(factory.find("bootstrap-material-set").repositoryId().name())
                .isEqualTo("bootstrap");
        assertThat(factory.proxies.hasConfigurationProxy()).isTrue();
        var internal = factory.find("bootstrap-config");
        int beforeAlias = fetches.get();
        GitProxyBinding alias = new GitProxyBinding(new RemoteAlias("bootstrap"),
                new GitProxyBinding.Bootstrap(), null);
        current.set(revision("r1", List.of(alias)));
        factory.proxies.activate(current::get, secrets);
        assertThat(fetches).hasValue(beforeAlias);
        var external = factory.find(alias.publicRepositoryName());
        assertThat(external.eventSource()).isSameAs(internal.eventSource());
        int beforeRemoval = fetches.get();

        current.set(revision("r2", List.of()));
        factory.proxies.activate(current::get, secrets);
        assertThatThrownBy(external::refresh).isInstanceOf(IllegalStateException.class);
        assertThat(factory.repositories.find(alias.publicRepositoryName()).isFailure()).isTrue();
        assertThat(fetches).hasValue(beforeRemoval);
        assertThat(factory.find("bootstrap-config")).isSameAs(internal);
        int beforeRevision = fetches.get();
        assertThat(file.revision()).isEmpty();
        assertThat(fetches).hasValue(beforeRevision + 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void appliesLatestRoutesWithoutRepeatingUnchangedFetch(boolean removed) {
        GitProxyBinding alias = new GitProxyBinding(new RemoteAlias("other"),
                new GitProxyBinding.Direct(URI.create("file:///repo.git"),
                        GitCredentialKind.NONE,
                        Optional.empty(), Optional.empty()), "main");
        current.set(revision("r1", List.of(alias)));
        OrionDocumentRevision second = revision("r2", removed ? List.of() : List.of(alias));
        ProxyFixture factory = factory(() -> current.set(second));
        factory.proxies.activate(current::get, secrets);
        assertThat(fetches).hasValue(1);
        assertThat(factory.proxies.applied(new VcRevision.Stored("r2"))).isTrue();
        assertThat(factory.repositories.isPublicRepositoryName(alias.publicRepositoryName())).isEqualTo(!removed);
        current.set(revision("r3", removed ? List.of() : List.of(alias)));
        factory.proxies.activate(current::get, secrets);
        assertThat(factory.proxies.applied(new VcRevision.Stored("r3"))).isTrue();
        assertThat(fetches).hasValue(1);
    }

    private ProxyFixture factory(Runnable duringFetch) {
        return new ProxyFixture(GitStorage.inMemory(runtime.events()),
                Map.of(), (location, transport, repository) -> {
                    fetches.incrementAndGet();
                    duringFetch.run();
                }, (location, transport, repository, received, updates, atomic) -> List.of());
    }

    private OrionDocumentRevision revision(String id, List<GitProxyBinding> bindings) {
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(
                new AccessControl(), Optional.empty(), List.of(), bindings, List.of(), List.of(), List.of()),
                List.of());
        return new OrionDocumentRevision(Result.of(document), new VcRevision.Stored(id));
    }
}
