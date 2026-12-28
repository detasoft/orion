package pro.deta.orion.git.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import java.net.URI;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialCodec;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeyMaterialRepository;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BootstrapProxyAliasTest {
    private static final Set<String> KNOWN_HOSTS = Set.of(
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEB");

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
    void opensAndClosesLocalGitHubAndProxyRepositories(@TempDir Path root) throws Exception {
        Map<String, String> environment = Map.of("ORION_REPO_ROOT", root.resolve("local").toString());
        NativeGitRepository local;
        NativeGitRepository github;
        NativeGitRepository ssh;
        NativeGitRepository proxy;
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), environment);
             GitRepositories repositories = new GitRepositories()) {
            local = factory.create("local:${env:ORION_REPO_ROOT}", GitAuthorizer.none())
                    .valueOrFailure("create local");
            assertThat(factory.open("local:local").valueOrFailure("open local")).isSameAs(local);
            repositories.register("local", local);
            assertThat(repositories.find("local").valueOrFailure("find local")).isSameAs(local);

            GitAuthorizer authorizer = GitAuthorizer.token(environment, "env:GITHUB_TOKEN");
            github = factory.create("proxy://git+https://github.com/octocat/Hello-World.git", authorizer)
                    .valueOrFailure("create github");
            repositories.register("github", github);

            GitAuthorizer sshKey = GitAuthorizer.sshKey(environment, "env:GIT_SSH_KEY", KNOWN_HOSTS);
            ssh = factory.create("proxy://git+ssh://git@example.org/team/repo.git", sshKey)
                    .valueOrFailure("create ssh");
            repositories.register("ssh", ssh);

            proxy = factory.create("proxy://git+file:///mirror.git", GitAuthorizer.none())
                    .valueOrFailure("create mirror");
            repositories.register("mirror", proxy);

            assertThat(repositories.registered("github")).containsSame(github);
            assertThat(repositories.registered("ssh")).containsSame(ssh);
            assertThat(repositories.registered("mirror")).containsSame(proxy);
            assertThat(proxy.repositoryId()).isNotEqualTo(github.repositoryId());
            for (NativeGitRepository repository : List.of(local, github, ssh, proxy)) {
                assertThat(repository.refs()).isEmpty();
                assertThat(repository.head()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
            }
            for (NativeGitRepository remote : List.of(github, ssh, proxy)) {
                assertThat(((ProxyNativeGitRepository) remote).syncObservation().status())
                        .isEqualTo(GitProxyConfiguration.SyncStatus.NOT_CHECKED);
            }
        }
        assertThatThrownBy(local::head).hasMessageContaining("closed");
        for (NativeGitRepository remote : List.of(github, ssh, proxy)) {
            assertThatThrownBy(remote::refresh).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Proxy binding is unavailable");
            assertThatThrownBy(remote.eventSource()::head).hasMessageContaining("closed");
        }
    }

    @Test
    void sshPasswordUsesTheReferencedSecretAndRejectsHttps(@TempDir Path root) throws Exception {
        GitAuthorizer authorizer = GitAuthorizer.sshPassword(Map.of("SSH_PASSWORD", "test-password"),
                "env:SSH_PASSWORD", KNOWN_HOSTS);
        try (GitCredentials credentials = authorizer.authorize()) {
            assertThat(credentials.kind()).isEqualTo(GitCredentialKind.PASSWORD);
            assertThat(credentials.copyCharacters()).containsExactly("test-password".toCharArray());
        }
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), Map.of())) {
            assertThatThrownBy(() -> factory.create("proxy://git+https://example.org/demo.git", authorizer))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void namedSshKeyChecksTheSelectedVersionAndPurposeAtEachConnection() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("password".toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     runtime.pkcs12Store("password".toCharArray()), new KeyMaterialCodec(options),
                     runtime.unstartedEvents()))) {
            GitAuthorizer latest = GitAuthorizer.sshKey(material, new KeyMaterialId("deploy", 0), KNOWN_HOSTS);
            KeyMaterialId first;
            KeyMaterialId host;
            try (KeyMaterialOperation edit = material.open(new VcRevision.Stored(material.revision()))) {
                first = edit.material("deploy", Set.of(KeyMaterialPurpose.SSH_CLIENT),
                        KeyMaterialAlgorithm.ED25519).generate(0);
                host = edit.material("host", Set.of(KeyMaterialPurpose.SSH_HOST),
                        KeyMaterialAlgorithm.ED25519).generate(0);
                edit.commit(VcChangeDescription.EMPTY);
            }
            try (GitCredentials credentials = latest.authorize()) {
                assertThat(credentials.kind()).isEqualTo(GitCredentialKind.PRIVATE_KEY);
            }
            GitAuthorizer missing = GitAuthorizer.sshKey(material, new KeyMaterialId("deploy", 2), KNOWN_HOSTS);
            assertThatThrownBy(missing::authorize).isInstanceOf(GeneralSecurityException.class);
            GitAuthorizer wrongPurpose = GitAuthorizer.sshKey(material, host, KNOWN_HOSTS);
            assertThatThrownBy(wrongPurpose::authorize).isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("SSH_CLIENT");

            try (KeyMaterialOperation edit = material.open(new VcRevision.Stored(material.revision()))) {
                edit.delete(first);
                edit.commit(VcChangeDescription.EMPTY);
            }
            assertThatThrownBy(latest::authorize).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("deploy");
        }
    }

    @Test
    void sshRequiresTrustedHostKeys() {
        Map<String, String> environment = Map.of("SECRET", "test-secret");
        assertThatThrownBy(() -> GitAuthorizer.sshKey(environment, "env:SECRET", Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitAuthorizer.sshPassword(environment, "env:SECRET", Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesProxyTokenOnlyOnRefresh(@TempDir Path root) {
        GitAuthorizer authorizer = GitAuthorizer.token(Map.of(), "env:GITHUB_TOKEN");
        try (GitRepositoryFactory factory = new GitRepositoryFactory(root, runtime.events(), Map.of());
             NativeGitRepository proxy = factory.create("proxy://git+https://example.org/demo.git", authorizer)
                     .valueOrFailure("create proxy")) {
            assertThatThrownBy(proxy::refresh)
                    .hasRootCauseMessage("Remote Git credential environment variable is not set");
            assertThatThrownBy(() -> factory.create("git+https://example.org/demo.git", authorizer))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void closingRegistryRevokesAllFilesSharingOneRemote() throws Exception {
        ProxyFixture fixture = factory(() -> {});
        BootstrapSourceConfig keys = configurationSource();
        keys.setPath("material.p12");
        GitRepositories repositories = fixture.repositories;
        GitFile config = fixture.bootstrap.initializeBootstrap(
                BootstrapSource.CONFIGURATION, configurationSource(), repositories).orElseThrow();
        GitFile material = fixture.bootstrap.initializeBootstrap(BootstrapSource.MATERIAL, keys, repositories).orElseThrow();
        NativeGitRepository first = fixture.repositories.registered(RepositoryName.BOOTSTRAP_CONFIG).orElseThrow();
        NativeGitRepository second = fixture.repositories.registered(RepositoryName.BOOTSTRAP_MATERIAL_SET)
                .orElseThrow();
        assertThat(first).isNotSameAs(second);
        assertThat(first.repositoryId()).isEqualTo(second.repositoryId());
        int beforeClose = fetches.get();
        assertThatThrownBy(() -> fixture.bootstrap.initializeBootstrap(BootstrapSource.MATERIAL, keys, repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source already registered: material");
        assertThat(repositories.registered(RepositoryName.BOOTSTRAP_MATERIAL_SET)).containsSame(second);

        try (GitRepositoryFactory factory = fixture.bootstrap) {
            repositories.close();
            for (GitFile file : List.of(config, material)) {
                assertThatThrownBy(file::revision).isInstanceOf(IllegalStateException.class)
                        .hasMessage("Proxy binding is unavailable");
            }
            assertThat(first.eventSource().head()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
            assertThat(fetches).hasValue(beforeClose);
        }
        assertThatThrownBy(first.eventSource()::head).hasMessageContaining("closed");
    }

    @Test
    void aliasReportsFirstBootstrapFetchWithoutRefreshing() {
        ProxyFixture factory = factory(() -> {});
        factory.bootstrap.initializeBootstrap(BootstrapSource.CONFIGURATION, configurationSource(), factory.repositories)
                .orElseThrow();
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
        GitFile file = factory.bootstrap.initializeBootstrap(BootstrapSource.CONFIGURATION, source, factory.repositories)
                .orElseThrow();
        factory.bootstrap.initializeBootstrap(BootstrapSource.MATERIAL, source, factory.repositories);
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
