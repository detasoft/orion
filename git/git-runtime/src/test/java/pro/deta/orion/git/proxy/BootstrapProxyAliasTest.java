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
import pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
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
            () -> current.get().result().valueOrFailure("document"), OrionKeyMaterial.unavailable());

    @Test
    void removingAliasRevokesOnlyPublicAccessAndKeepsTheOriginalFile() {
        NativeGitRepositoryFactory factory = factory(() -> {});
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation("git+file:///configuration.git");
        source.setRef("main");
        source.setPath("orion.xml");
        source.setAuth(Map.of());
        GitFile file = factory.resolveBootstrap("configuration", source, true).orElseThrow();
        factory.resolveBootstrap("material", source, true);
        assertThat(factory.bootstrapRepositoryName("material")).contains("bootstrap");
        assertThat(factory.hasConfigurationProxy()).isTrue();
        var internal = factory.provider().retained("bootstrap");
        GitProxyBinding alias = new GitProxyBinding(new RemoteAlias("bootstrap"),
                new GitProxyBinding.Bootstrap(), null);
        current.set(revision("r1", List.of(alias)));
        factory.activate(current::get, secrets);
        var external = (ProxyNativeGitRepository) factory.provider().retained(alias.publicRepositoryName());
        assertThat(external.eventSource()).isSameAs(internal.eventSource());
        assertThat(fetches).hasValue(2);

        current.set(revision("r2", List.of()));
        factory.activate(current::get, secrets);
        assertThatThrownBy(external::refresh).isInstanceOf(IllegalStateException.class);
        assertThat(factory.provider().openForRead(alias.publicRepositoryName()).isFailure()).isTrue();
        assertThat(factory.provider().retained("bootstrap")).isSameAs(internal);
        assertThat(file.revision()).isEmpty();
        assertThat(fetches).hasValue(3);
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
        NativeGitRepositoryFactory factory = factory(() -> current.set(second));
        factory.activate(current::get, secrets);
        assertThat(fetches).hasValue(1);
        assertThat(factory.applied(new VcRevision.Stored("r2"))).isTrue();
        assertThat(factory.provider().isPublicRepositoryName(alias.publicRepositoryName())).isEqualTo(!removed);
        current.set(revision("r3", removed ? List.of() : List.of(alias)));
        factory.activate(current::get, secrets);
        assertThat(factory.applied(new VcRevision.Stored("r3"))).isTrue();
        assertThat(fetches).hasValue(1);
    }

    private NativeGitRepositoryFactory factory(Runnable duringFetch) {
        return new NativeGitRepositoryFactory(NativeGitRepositoryBackend.inMemory(runtime.events()),
                new BootstrapSecretResolver(Map.of()), (location, transport, repository) -> {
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
