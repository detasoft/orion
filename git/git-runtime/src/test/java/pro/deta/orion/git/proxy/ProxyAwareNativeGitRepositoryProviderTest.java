package pro.deta.orion.git.proxy;

import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.git.client.GitClientFailure;
import pro.deta.orion.git.client.GitClientTransportException;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pro.deta.orion.git.proxy.GitProxyConfiguration.SyncStatus.*;
import pro.deta.orion.test.integration.git.FileTestSupport;

class ProxyAwareNativeGitRepositoryProviderTest {
    private static final String MATERIAL_CACHE =
            "bootstrap/proxy-yaml-50e08f5b5f67c823a5c8703aa3602bd3a0b153adfb487666603eaf19b54db723";

    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void bootstrapKeepsItsNameAndInstanceIndependentlyOfUiProxies() throws Exception {
        AtomicInteger pushes = new AtomicInteger();
        ProxyFixture provider = provider(new AtomicInteger(), pushes);
        String name = prepare(provider, "configuration", remoteSource("orion.xml"));
        NativeGitRepository bootstrap = provider.repositories.find(name).valueOrFailure("bootstrap");
        OrionDocument empty = OrionDocument.withAccessControl(new AccessControl());

        assertThat(name).isEqualTo("bootstrap-config");
        assertThat(bootstrap.name()).isEqualTo(name);

        OrionDocument configured = proxyDocument("user-proxy", "file:///upstream.git");
        provider.proxies.activate(() -> revision(configured), secrets(configured));
        NativeGitRepository uiProxy = provider.repositories.find("proxy/system/user-proxy").valueOrFailure("UI proxy");
        assertThat(uiProxy.name()).isEqualTo("proxy/system/user-proxy");
        assertThat(uiProxy).isNotSameAs(bootstrap);
        assertThat(provider.repositories.find("bootstrap-config").valueOrFailure("bootstrap")).isSameAs(bootstrap);

        provider.proxies.activate(() -> revision(empty), secrets(empty));
        assertThat(provider.repositories.find("bootstrap-config").valueOrFailure("bootstrap")).isSameAs(bootstrap);
        assertThatThrownBy(uiProxy::refs).isInstanceOf(IllegalStateException.class);
        FileTestSupport.initialize(bootstrap, "main");
        try (GitFileAccess access = bootstrap.ref("main").open()) {
            access.entry("orion.xml").write(new byte[] {1});
            VcRevision.Stored commit = access.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "save"));
            bootstrap.ref("main").update(access.baseRevision(), commit);
        }

        assertThat(pushes).hasValue(1);
    }

    @Test
    void publicAliasRefreshesAndPublishesUsingItsOwnAuthorizationIdentity() throws Exception {
        var refreshes = new AtomicInteger();
        var pushes = new AtomicInteger();
        var provider = provider(refreshes, pushes);
        var document = proxyDocument("configuration", "file:///upstream.git");
        String endpoint = "proxy/system/configuration";
        assertThat(provider.repositories.isPublicRepositoryName(endpoint)).isFalse();
        provider.proxies.activate(() -> revision(document), secrets(document));

        assertThat(provider.repositories.isPublicRepositoryName(endpoint)).isTrue();
        assertThat(provider.repositories.isRegistered(endpoint)).isTrue();
        var repository = provider.repositories.find(endpoint).valueOrFailure("public proxy");
        assertThat(repository.name()).isEqualTo(endpoint);
        assertThat(refreshes).hasValue(2);
        var update = FileTestSupport.prepared(repository, "refs/heads/main", "public push",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("file").write(new byte[]{1});
            return null;
        });
        var authorizedNames = new ArrayList<String>();
        var statuses = repository.publishPack(update.pack(), update.refUpdates(), true,
                new GitNativeRepositoryAccessHook() {
                    @Override
                    public void beforeUpdate(String repositoryName, String refName, boolean force) {
                        authorizedNames.add(repositoryName);
                    }
                });
        assertThat(statuses).extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.APPLIED);
        assertThat(authorizedNames).containsExactly(endpoint);
        assertThat(pushes).hasValue(1);
        assertThat(
                        repository.ref("refs/heads/main").<byte[], Exception>read(
                                        file -> file.entry("file").readBytes()))
                .isEqualTo(new byte[] {1});
        assertThat(provider.repositories.isPublicRepositoryName(
                proxyCacheName(document))).isFalse();
    }

    @Test
    void removedOrReboundAliasCannotUseItsOldHandleOrCreateALocalRepository(@TempDir Path root) throws Exception {
        GitStorage backend = GitStorage.file(root, testRuntime.events());
        ProxyFixture provider = provider(backend);
        testRuntime.own(provider.bootstrap);
        testRuntime.own(provider.repositories);
        String endpoint = "proxy/system/configuration";
        var first = proxyDocument("configuration", "file:///first.git");
        provider.proxies.activate(() -> revision(first), secrets(first));
        var retained = provider.repositories.find(endpoint).valueOrFailure("original proxy");
        var second = proxyDocument("configuration", "file:///second.git");
        provider.proxies.activate(() -> revision(second), secrets(second));
        assertThatThrownBy(retained::refs).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(retained.ref("main")::head).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(
                        () -> {
                            FileTestSupport.initialize(retained, "refs/heads/main");
                            try (GitFileAccess fileAccess =
                                    retained.ref("refs/heads/main").open()) {
                                fileAccess.entry("file").write(new byte[] {1});
                                VcRevision.Stored commit = fileAccess.commit(
                                        new VcChangeDescription(
                                                VcChangeAuthor.EMPTY, "stale handle"));
                                retained.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
                            }
                        })
                .isInstanceOf(IllegalStateException.class);
        var replacement = provider.repositories.find(endpoint).valueOrFailure("rebound proxy");
        RepositoryName cache = RepositoryName.parse(replacement.repositoryId().name());
        RepositoryName alias = RepositoryName.parse(endpoint);
        assertThat(backend.exists(cache)).isTrue();
        assertThat(backend.exists(alias)).isFalse();
        var empty = OrionDocument.withAccessControl(new AccessControl());
        provider.proxies.activate(() -> revision(empty), secrets(empty));
        assertThatThrownBy(replacement::refs).isInstanceOf(IllegalStateException.class);
        for (String name : List.of(endpoint, "proxy/system/missing", "proxy%2fsystem%2fmissing")) {
            assertThat(provider.repositories.isPublicRepositoryName(name)).isFalse();
            assertThat(provider.repositories.isRegistered(name)).isFalse();
            assertThat(provider.repositories.find(name)).isInstanceOf(Result.Failure.class);
        }
        assertThat(backend.exists(cache)).isTrue();
        assertThat(backend.exists(alias)).isFalse();
    }

    @Test
    void aliasCollisionLeavesTheActiveProxyAndLocalRepositoryIntact() throws Exception {
        GitStorage backend = GitStorage.inMemory(testRuntime.events());
        var provider = provider(backend);
        var first = proxyDocument("first", "file:///first.git");
        provider.proxies.activate(() -> revision(first), secrets(first));
        var retained = provider.repositories.find("proxy/system/first").valueOrFailure("active proxy");
        NativeGitRepository local = provider.bootstrap.create(
                RepositoryName.parse("proxy/system/occupied"), provider.storage).valueOrFailure("create local");
        FileTestSupport.initialize(local, "refs/heads/main");
        try (GitFileAccess fileAccess = local.ref("refs/heads/main").open()) {
            fileAccess.entry("local").write(new byte[] {2});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "local content"));
            local.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
        }

        var collision = proxyDocument("occupied", "file:///other.git");

        assertThatThrownBy(() -> provider.proxies.activate(() -> revision(collision), secrets(collision)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
        assertThat(provider.repositories.isRegistered("proxy/system/first")).isTrue();
        assertThat(retained.refs()).isEmpty();
        assertThat(
                        local.ref("refs/heads/main").<byte[], Exception>read(
                                        file -> file.entry("local").readBytes()))
                .isEqualTo(new byte[] {2});
    }

    @Test
    void retriesOnlyTheSelectedAliasAndRetainsFailedBindingsForRecovery() {
        var visited = new ArrayList<String>();
        var unavailable = new AtomicBoolean(true);
        var provider = new ProxyFixture(GitStorage.inMemory(testRuntime.events()),
                Map.of(), (location, transport, repository) -> {
                    visited.add(location.remoteUri().getPath());
                    if (location.remoteUri().getPath().equals("/other.git") && unavailable.get()) {
                        throw new BootstrapGitProxyException("authentication", AUTHENTICATION_FAILED);
                    }
                }, (location, transport, repository, received, updates, atomic) -> List.of());
        OrionDocument initial = proxyDocument("configuration", "file:///upstream.git");
        var current = new AtomicReference<>(initial);
        provider.proxies.activate(() -> revision(current.get()), secrets(initial));
        visited.clear();
        var added = proxyDocument("other", "file:///other.git").system().proxies().getFirst();
        current.set(new OrionDocument(new OrionDocument.SystemConfiguration(initial.system().accessControl(),
                Optional.empty(), List.of(), List.of(initial.system().proxies().getFirst(), added),
                        initial.system().connections(),
                initial.system().oidcProviders(), initial.system().invitations()), List.of()));

        provider.proxies.activate(() -> revision(current.get()), secrets(current.get()));
        assertThat(provider.proxies.syncObservation(added).status()).isEqualTo(AUTHENTICATION_FAILED);
        unavailable.set(false);
        assertThat(provider.proxies.retry(added.alias())
                .valueOrFailure("retry").status()).isEqualTo(SUCCESS);
        assertThat(visited).containsExactly("/other.git", "/other.git");
        assertThat(provider.proxies.syncObservation(initial.system().proxies().getFirst()).status()).isEqualTo(SUCCESS);
        assertThat(provider.repositories.registeredNames()).isEmpty();
    }

    @Test
    void observesActiveBindingsWithoutRefreshingOrPublishingAndTracksConfigurationIdentity() {
        AtomicInteger refreshes = new AtomicInteger();
        AtomicInteger pushes = new AtomicInteger();
        var provider = provider(refreshes, pushes);
        OrionDocument document = proxyDocument("configuration", "file:///upstream.git");
        GitProxyBinding binding = document.system().proxies().getFirst();
        assertThat(provider.proxies.syncObservation(binding).status()).isEqualTo(NOT_CHECKED);
        provider.proxies.activate(() -> revision(document), secrets(document));
        refreshes.set(0);

        var observation = provider.proxies.syncObservation(binding);

        assertThat(observation.status()).isEqualTo(SUCCESS);
        assertThat(observation.observedAt()).isNotNull();
        assertThat(provider.proxies.syncObservation(binding)).isEqualTo(observation);
        assertThat(provider.proxies.syncObservation(
                proxyDocument("configuration", "file:///other.git").system().proxies().getFirst()).status())
                .isEqualTo(NOT_CHECKED);
        assertThat(refreshes).hasValue(0);
        assertThat(pushes).hasValue(0);
    }

    @Test
    void recordsSafeNativeAuthenticationFailureThenRecovery() {
        var failure = new AtomicReference<GitClientFailure>();
        var provider = new ProxyFixture(
                GitStorage.inMemory(testRuntime.events()), Map.of(),
                (location, transport, repository) -> {
                    if (failure.get() != null) {
                        new NativeBootstrapGitFetcher().fetch(location, (service, uri, options) -> {
                            throw new GitClientTransportException(
                                    failure.get().kind(), failure.get().retryable(), failure.get().message());
                        }, repository);
                    }
                }, (location, transport, repository, received, updates, atomic) -> List.of());
        OrionDocument document = proxyDocument("configuration", "file:///upstream.git");
        GitProxyBinding binding = document.system().proxies().getFirst();
        provider.proxies.activate(() -> revision(document), secrets(document));
        failure.set(new GitClientFailure(GitClientFailure.Kind.AUTHENTICATION_FAILED,
                GitClientFailure.Phase.OPEN, false, "private upstream response with secret", null));
        String internal = binding.publicRepositoryName();

        assertThatThrownBy(() -> provider.repositories.find(internal))
                .hasMessageNotContaining("secret")
                .hasCauseInstanceOf(GitClientTransportException.class)
                .cause().hasMessage("private upstream response with secret");
        assertThat(provider.proxies.syncObservation(binding).status()).isEqualTo(AUTHENTICATION_FAILED);
        var failedAt = provider.proxies.syncObservation(binding).observedAt();
        assertThat(failedAt).isNotNull();

        failure.set(new GitClientFailure(GitClientFailure.Kind.TIMEOUT,
                GitClientFailure.Phase.OPEN, true, "private timeout details", null));
        assertThatThrownBy(() -> provider.repositories.find(internal)).hasMessageNotContaining("private");
        assertThat(provider.proxies.syncObservation(binding).status()).isEqualTo(UNAVAILABLE);

        failure.set(null);
        provider.repositories.find(internal).valueOrFailure("recovered");
        assertThat(provider.proxies.syncObservation(binding).status()).isEqualTo(SUCCESS);
        assertThat(provider.proxies.syncObservation(binding).observedAt()).isAfterOrEqualTo(failedAt);
    }

    @Test
    void passesPreparedPackUnchangedToTheUpstreamPusher() throws Exception {
        ArrayList<byte[]> forwarded = new ArrayList<>();
        ProxyFixture provider = new ProxyFixture(
                GitStorage.inMemory(testRuntime.events()), Map.of(),
                (location, transport, repository) -> { },
                (location, transport, repository, received, updates, atomic) -> {
                    ByteArrayOutputStream exported = new ByteArrayOutputStream();
                    try (GitReader reader = repository.openReader()) {
                        reader.writePack(reader.packs(received.orElseThrow()).getFirst(),
                                new OutputStreamBufferedByteOutput(exported));
                    }
                    forwarded.add(exported.toByteArray());
                    return Collections.nCopies(updates.size(), true);
                });
        String name = prepare(provider, "configuration", remoteSource("orion.xml"));
        NativeGitRepository repository = provider.repositories.find(name).valueOrFailure("repository");
        var prepared = FileTestSupport.prepared(repository, "main", "prepared", VcChangeAuthor.EMPTY,
                fileAccess -> {
            fileAccess.entry("orion.xml").write(new byte[]{1});
            return null;
        });

        GitOperationException.requireSuccess(repository.publishPack(
                prepared.pack(), prepared.refUpdates(), true, GitNativeRepositoryAccessHook.ALLOW_ALL));

        assertThat(forwarded).hasSize(1);
        assertThat(forwarded.getFirst()).isEqualTo(prepared.pack());
    }

    @Test
    void checksRefAccessBeforeForwardingAnInternalPack() throws Exception {
        AtomicInteger pushes = new AtomicInteger();
        ProxyFixture provider = provider(new AtomicInteger(), pushes);
        String name = prepare(provider, "configuration", remoteSource("orion.xml"));
        NativeGitRepository repository = provider.repositories.find(name).valueOrFailure("repository");
        var prepared = FileTestSupport.prepared(repository, "refs/heads/main", "update",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("orion.xml").write("updated".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        Map<String, String> initialRefs = repository.refs();
        GitNativeRepositoryAccessHook denied = new GitNativeRepositoryAccessHook() {
            @Override
            public void beforeUpdate(String repositoryName, String refName, boolean force) {
                assertThat(repositoryName).isEqualTo(name);
                throw new AccessDeniedException("denied", null);
            }
        };

        assertThat(repository.publishPack(prepared.pack(), prepared.refUpdates(), true, denied))
                .extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.ACCESS_DENIED);
        assertThat(pushes).hasValue(0);
        assertThat(repository.refs()).isEqualTo(initialRefs);

        GitOperationException.requireSuccess(repository.publishPack(
                prepared.pack(), prepared.refUpdates(), true, GitNativeRepositoryAccessHook.ALLOW_ALL));
        assertThat(pushes).hasValue(1);
    }

    @Test
    void keepsActiveBootstrapCacheInternalWhileOrdinaryNamesRemainPublic() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());
        String name = prepare(provider, "configuration", remoteSource("orion.xml"));

        assertThat(provider.repositories.isPublicRepositoryName("bootstrap")).isFalse();
        assertThat(provider.repositories.isPublicRepositoryName(name)).isTrue();
        assertThat(provider.repositories.find(name)).isInstanceOf(Result.Success.class);
        assertThat(provider.repositories.isPublicRepositoryName("team/repo")).isTrue();
        activateEmpty(provider);
        assertThat(provider.repositories.isPublicRepositoryName(name)).isTrue();
    }

    @Test
    void canonicalizesBeforeProxyBindingLookupAndBackendAccess() throws Exception {
        AtomicInteger refreshes = new AtomicInteger();
        AtomicInteger publishes = new AtomicInteger();
        ProxyFixture provider = provider(refreshes, publishes);
        String name = prepare(provider, "configuration", remoteSource("orion.xml"));
        activateEmpty(provider);
        refreshes.set(0);

        NativeGitRepository repository = provider.repositories.find(name.replace("/", "%2F"))
                .valueOrFailure("proxy repository");
        assertThat(refreshes).hasValue(1);
        NativeGitRepository writable = provider.repositories.find(name.replace("/", "%5C"))
                .valueOrFailure("repository");
        assertThat(refreshes).hasValue(2);
        FileTestSupport.initialize(writable, "refs/heads/main");
        try (GitFileAccess fileAccess = writable.ref("refs/heads/main").open()) {
            fileAccess.entry("orion.xml").write("configuration".getBytes(StandardCharsets.UTF_8));
            assertThat(refreshes).hasValue(2);
            assertThat(publishes).hasValue(0);
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "save through proxy"));
            writable.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
        }

        assertThat(repository.name()).isEqualTo(name);
        assertThat(writable.name()).isEqualTo(name);
        assertThat(refreshes).hasValue(3);
        assertThat(publishes).hasValue(1);
    }

    @Test
    void canonicalizesLocalBootstrapRepositoryIdentity() {
        ProxyFixture provider = provider(
                new AtomicInteger(),
                new AtomicInteger());

        Optional<GitFile> file = provider.bootstrap.initializeBootstrap(
                "configuration",
                localSource("team%2Frepo"), provider.repositories);

        assertThat(file).isPresent();
        assertThat(provider.find("bootstrap-config").repositoryId().name())
                .isEqualTo("team/repo");
        assertThat(provider.proxies.hasConfigurationProxy()).isFalse();
        assertThat(provider.repositories.isRegistered("team/repo")).isFalse();
        assertThat(provider.bootstrap.backingExists("team/repo", provider.storage)).isTrue();
        assertThatThrownBy(() -> prepare(provider, "configuration", localSource("other")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source already registered: configuration");
        assertThat(provider.bootstrap.backingExists("other", provider.storage)).isFalse();
    }

    @Test
    void rejectsUnknownBootstrapSourceBeforeOpeningRepository() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());

        assertThatThrownBy(() -> provider.bootstrap.initializeBootstrap(
                "other", localSource("ordinary"), provider.repositories))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown bootstrap source");
        assertThat(provider.bootstrap.backingExists("ordinary", provider.storage)).isFalse();
    }

    @Test
    void rejectsInvalidLocalBootstrapRepositoryNames() {
        ProxyFixture provider = provider(
                new AtomicInteger(),
                new AtomicInteger());

        for (String name : List.of(
                "/repo", "../repo", "%2E%2E/repo", "%GG", "Repo", "repo.git")) {
            assertThatThrownBy(() -> provider.bootstrap.initializeBootstrap(
                    "configuration",
                    localSource(name), provider.repositories))
                    .as("local repository name %s", name)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void refreshesBootstrapProxyBeforeEachLogicalRead() {
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = provider(
                refreshes,
                new AtomicInteger());

        String repositoryName = prepare(provider, "configuration",
                remoteSource("orion.xml"));
        provider.repositories.find(repositoryName).valueOrFailure("open proxy");
        provider.repositories.find(repositoryName).valueOrFailure("open proxy");

        assertThat(refreshes).hasValue(3);
    }

    @Test
    void reusesCanonicalProxyAliasOnlyForMatchingAuthentication() {
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = provider(
                refreshes,
                new AtomicInteger(),
                Map.of("BOOTSTRAP_TOKEN", "secret"));

        String configurationRepository = prepare(provider, "configuration",
                remoteHttpSource(
                        "git+https://EXAMPLE.test:443/orion.git",
                        "orion.xml",
                        "env:BOOTSTRAP_TOKEN"));
        String materialRepository = prepare(provider, "material",
                remoteHttpSource(
                        "git+https://example.test/orion.git",
                        "material.p12",
                        "env:BOOTSTRAP_TOKEN"));

        assertThat(refreshes).hasValue(2);
        assertThat(provider.find(materialRepository).eventSource())
                .isSameAs(provider.find(configurationRepository).eventSource());
    }

    @Test
    void rejectsRepeatedConfigurationBeforeRefreshingTheRepository() {
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = provider(refreshes, new AtomicInteger());
        BootstrapSourceConfig source = remoteSource("orion.xml");
        String name = prepare(provider, "configuration", source);
        NativeGitRepository original = provider.repositories.registered(name).orElseThrow();

        assertThatThrownBy(() -> prepare(provider, "configuration", source))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source already registered: configuration");
        assertThat(refreshes).hasValue(1);
        assertThat(provider.repositories.registered(name)).containsSame(original);
    }

    @Test
    void rejectsConflictingAuthenticationWithoutReplacingTheOriginalBinding() {
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = provider(
                refreshes,
                new AtomicInteger(),
                Map.of(
                        "CONFIGURATION_TOKEN", "configuration-secret",
                        "MATERIAL_TOKEN", "material-secret"));
        BootstrapSourceConfig configuration = remoteHttpSource(
                "git+https://example.test/orion.git",
                "orion.xml",
                "env:CONFIGURATION_TOKEN");
        BootstrapSourceConfig conflicting = remoteHttpSource(
                "git+https://EXAMPLE.test:443/orion.git",
                "material.p12",
                "env:MATERIAL_TOKEN");
        String repositoryName = prepare(provider, "configuration", configuration);
        NativeGitRepository original = provider.repositories.registered(repositoryName).orElseThrow();

        assertThatThrownBy(() -> prepare(provider, "material", conflicting))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap proxy binding configuration conflicts");
        assertThat(provider.repositories.registered(repositoryName)).containsSame(original);
        assertThat(provider.repositories.isRegistered(RepositoryName.BOOTSTRAP_MATERIAL_SET)).isFalse();
        assertThat(refreshes).hasValue(1);

        BootstrapSourceConfig material = remoteHttpSource(
                "git+https://example.test/material.git", "material.p12", "env:MATERIAL_TOKEN");
        assertThat(prepare(provider, "material", material)).isEqualTo("bootstrap-material-set");
        assertThat(refreshes).hasValue(2);
    }

    @Nested
    class ProxyFileOperations {
        private final AtomicInteger refreshes = new AtomicInteger();
        private final AtomicInteger pushes = new AtomicInteger();
        private boolean reject;
        private GitRef main;
        private GitRef other;
        private GitFile file;

        @BeforeEach
        void openProxy() {
            ProxyFixture provider = new ProxyFixture(
                    GitStorage.inMemory(testRuntime.events()),
                    Map.of(),
                    (location, transport, repository) -> refreshes.incrementAndGet(),
                    (location, transport, repository, received, updates, atomic) -> {
                        pushes.incrementAndGet();
                        return Collections.nCopies(updates.size(), !reject);
                    });
            String name = prepare(provider, "configuration", remoteSource("orion.xml"));
            activateEmpty(provider);
            NativeGitRepository writable = provider.repositories.find(name).valueOrFailure("proxy");
            main = writable.ref("main");
            other = writable.ref("other");
            file = main.file("orion.xml");
        }

        @Test
        void pushesOnlyWhenPublishingTheCommit() throws Exception {
            try (GitFileAccess files = main.openOrEmpty()) {
                files.entry("orion.xml").write(new byte[]{1});
                VcRevision.Stored first = files.commit(VcChangeDescription.EMPTY);
                assertThat(pushes).hasValue(0);
                main.update(files.baseRevision(), first);
            }
            assertThat(pushes).hasValue(1);
        }

        @Test
        void fileWriteRefreshesTwiceAndPushesOnce() throws Exception {
            VcRevision.Stored first = publish(1);
            CommitId updated = file.write(new CommitId(first.value()), new byte[]{2}, VcChangeDescription.EMPTY);
            assertThat(refreshes).hasValue(2);
            assertThat(pushes).hasValue(1);
            assertThat(file.read(updated)).containsExactly(2);
            assertThat(refreshes).hasValue(2);
            assertThat(file.revision()).contains(updated);
            assertThat(refreshes).hasValue(3);
        }

        @Test
        void rejectsAnotherBranchBeforeContactingUpstream() throws Exception {
            VcRevision.Stored first = publish(1);
            VcRevision.Stored current = publish(2);
            assertThatThrownBy(() -> other.update(current, first)).isInstanceOf(IllegalArgumentException.class);
            assertThat(refreshes).hasValue(0);
            assertThat(pushes).hasValue(0);
        }

        @Test
        void creatingAnExistingBranchRefreshesWithoutPushing() throws Exception {
            VcRevision.Stored first = publish(1);
            publish(2);
            assertThatThrownBy(() -> main.createAt(first)).isInstanceOf(GitRefConflictException.class);
            assertThat(refreshes).hasValue(1);
            assertThat(pushes).hasValue(0);
        }

        @Test
        void rejectedPushLeavesTheLocalHeadUnchanged() throws Exception {
            VcRevision.Stored first = publish(1);
            VcRevision.Stored current = publish(2);
            reject = true;
            assertThatThrownBy(() -> main.update(current, first)).isInstanceOf(GitRefConflictException.class);
            assertThat(refreshes).hasValue(1);
            assertThat(pushes).hasValue(1);
            assertThat(main.head()).contains(current);
        }

        private VcRevision.Stored publish(int value) throws Exception {
            try (GitFileAccess files = main.openOrEmpty()) {
                files.entry("orion.xml").write(new byte[]{(byte) value});
                main.update(files.baseRevision(), files.commit(VcChangeDescription.EMPTY));
            }
            VcRevision.Stored current = main.head().orElseThrow();
            refreshes.set(0);
            pushes.set(0);
            return current;
        }
    }

    @Test
    void routesProxyFileSavesThroughUpstreamCompareAndSet() throws Exception {
        AtomicInteger refreshes = new AtomicInteger();
        AtomicInteger pushes = new AtomicInteger();
        ProxyFixture provider = provider(
                refreshes,
                pushes);
        String repositoryName = prepare(provider, "configuration",
                remoteSource("orion.xml"));

        assertThat(refreshes).hasValue(1);
        NativeGitRepository writable = provider.repositories.find(repositoryName).valueOrFailure("repository");
        assertThat(refreshes).hasValue(2);
        FileTestSupport.initialize(writable, "refs/heads/main");
        try (GitFileAccess fileAccess = writable.ref("refs/heads/main").open()) {
            fileAccess.entry("orion.xml").write("configuration".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored first = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initialize configuration"));
            VcRevision.Stored tip;
            try (GitFileAccess next = writable.openFiles(first)) {
                next.entry("README.md").write(new byte[] {1});
                tip = next.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "add readme"));
            }
            assertThat(refreshes).hasValue(2);
            assertThat(pushes).hasValue(0);
            assertThat(writable.refs().get("refs/heads/main"))
                    .isEqualTo(((VcRevision.Stored) fileAccess.baseRevision()).value());
            writable.ref("refs/heads/main").update(fileAccess.baseRevision(), tip);
            assertThat(writable.refs()).containsEntry("refs/heads/main", tip.value());
        }

        assertThat(refreshes).hasValue(3);
        assertThat(pushes).hasValue(1);

        NativeGitRepository repository = provider.repositories.find(repositoryName)
                .valueOrFailure("open local proxy");
        assertThat(pushes).hasValue(1);
        assertThat(refreshes).hasValue(4);
        assertThat(
                        repository.ref("refs/heads/main").<byte[], Exception>read(
                                        file -> file.entry("orion.xml").readBytes()))
                .isEqualTo("configuration".getBytes(StandardCharsets.UTF_8));
        {
            NativeGitRepository modifiedRepository = provider.repositories.find(repositoryName).valueOrFailure("repository");
            FileTestSupport.initialize(modifiedRepository, "refs/heads/main");
            try (GitFileAccess fileAccess =
                    modifiedRepository.ref("refs/heads/main").open()) {
                fileAccess.entry("orion.xml").delete();
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(
                                VcChangeAuthor.EMPTY, "delete configuration"));
                modifiedRepository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
            }
        }
        assertThat(pushes).hasValue(2);
        assertThatThrownBy(
                        () ->
                                repository.ref("refs/heads/main").read(
                                                file -> file.entry("orion.xml").readBytes()))
                .isInstanceOf(GitOperationException.class);
    }

    @Test
    void oneReadHandleRefreshesOnceAcrossMultipleRepositoryReads() throws Exception {
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = provider(refreshes, new AtomicInteger());
        String repositoryName = prepare(provider, "configuration", remoteSource("orion.xml"));

        NativeGitRepository repository = provider.repositories.find(repositoryName).valueOrFailure("open proxy");
        repository.refs();
        repository.readObject(new ObjectId("0".repeat(40)));
        repository.index().withAccess(access2 -> {
            {
                GitStorageAccess storageAccess = repository.storage().createAccess();
                try {
                    GitObjectRead.exists(storageAccess, access2, new ObjectId("0".repeat(40)));

                    assertThat(refreshes).hasValue(2);
                    return null;
                } finally {
                    storageAccess.discard();
                }
            }
        });
    }

    @Test
    void proxyHandleRejectsDirectObjectMutation() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());
        String repositoryName = prepare(provider, "configuration", remoteSource("orion.xml"));
        NativeGitRepository repository = provider.repositories.find(repositoryName).valueOrFailure("open proxy");

        assertThatThrownBy(() -> repository.writeObject(GitObjectType.BLOB, new byte[]{1}))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void retainedProxyHandleRoutesSavesThroughProviderPublication() throws Exception {
        AtomicInteger pushes = new AtomicInteger();
        ProxyFixture provider = provider(new AtomicInteger(), pushes);
        String repositoryName = prepare(provider, "configuration", remoteSource("orion.xml"));
        NativeGitRepository repository = provider.repositories.find(repositoryName).valueOrFailure("find proxy alias");

        FileTestSupport.initialize(repository, "refs/heads/main");
        try (GitFileAccess fileAccess =
                repository.ref("refs/heads/main").open()) {
            fileAccess.entry("orion.xml").write("updated".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "update configuration"));
            repository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
        }

        assertThat(pushes).hasValue(1);
        FileTestSupport.initialize(repository, "refs/heads/main");
        try (GitFileAccess fileAccess =
                repository.ref("refs/heads/main").open()) {
            fileAccess.entry("orion.xml").delete();
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "delete configuration"));
            repository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
        }

        assertThat(pushes).hasValue(2);
        assertThatThrownBy(
                        () ->
                                repository.ref("refs/heads/main").read(
                                                file -> file.entry("orion.xml").readBytes()))
                .isInstanceOf(GitOperationException.class);
    }

    @Test
    void keepsOrdinaryLocalRepositoriesDirect() throws Exception {
        GitStorage backend = GitStorage.inMemory(testRuntime.events());
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = new ProxyFixture(backend, Map.of(),
                (location, transport, repository) -> refreshes.incrementAndGet(), (location, transport,
                repository, received, updates, atomic) ->
                        Collections.nCopies(updates.size(), true));
        provider.repositories.register("local",
                provider.bootstrap.create(RepositoryName.parse("local"), backend).valueOrFailure("local"));

        {
            NativeGitRepository modifiedRepository = provider.repositories.find("local").valueOrFailure("repository");
            FileTestSupport.initialize(modifiedRepository, "refs/heads/main");
            try (GitFileAccess fileAccess =
                    modifiedRepository.ref("refs/heads/main").open()) {
                fileAccess.entry("file.txt").write(new byte[] {1});
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "direct"));
                modifiedRepository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
            }
        }

        assertThat(refreshes).hasValue(0);
        assertThat(provider.repositories.find("local")).isNotNull();
    }

    @Test
    void activeProviderCannotReenterExternalBootstrapResolution() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());
        prepare(provider, "configuration", remoteSource("orion.xml"));
        activateEmpty(provider);

        assertThatThrownBy(() -> prepare(provider, "configuration", remoteSource("orion.xml")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fixed after activation");
        assertThatThrownBy(() -> provider.bootstrap.initializeBootstrap(
                "configuration", localSource("ordinary"), provider.repositories))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fixed after activation");
    }

    @Test
    void activationAtomicallyReplacesPersistentBindingCatalog() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());
        OrionDocument first = proxyDocument("first", "file:///first.git");
        OrionDocument second = proxyDocument("second", "file:///second.git");
        String firstName = proxyCacheName(first);
        String secondName = proxyCacheName(second);

        provider.proxies.activate(() -> revision(first), secrets(first));
        assertThat(provider.repositories.find("proxy/system/first")).isInstanceOf(Result.Success.class);
        assertUnavailableCache(provider, firstName);
        provider.proxies.activate(() -> revision(second), secrets(second));

        assertUnavailableCache(provider, firstName);
        assertThat(provider.repositories.find("proxy/system/second")).isInstanceOf(Result.Success.class);
        assertUnavailableCache(provider, secondName);
    }

    @Test
    void activationKeepsBothYamlSourcesPrivate() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());
        String first = prepare(provider, "configuration", remoteSource("orion.xml"));
        BootstrapSourceConfig material = remoteSource("material.p12");
        material.setLocation("git+file:///material.git");
        String second = prepare(provider, "material", material);
        OrionDocument incomplete = proxyDocument("configuration", "file:///upstream.git");

        provider.proxies.activate(() -> revision(incomplete), secrets(incomplete));
        assertThat(provider.repositories.find(first)).isInstanceOf(Result.Success.class);
        assertThat(provider.repositories.find(second)).isInstanceOf(Result.Success.class);
        assertThat(provider.repositories.registeredNames()).isEmpty();
    }

    @Test
    void retryPreservesTheInternalBootstrapSource() {
        ProxyFixture provider = provider(new AtomicInteger(), new AtomicInteger());
        String source = prepare(provider, "configuration", remoteSource("orion.xml"));
        OrionDocument document = proxyDocument("unrelated", "file:///other.git");

        provider.proxies.activate(() -> revision(document), secrets(document));
        assertThat(provider.repositories.find(source)).isInstanceOf(Result.Success.class);

        provider.proxies.retry(new RemoteAlias("unrelated"));

        assertThat(provider.repositories.find(source)).isInstanceOf(Result.Success.class);
        provider.proxies.activate(() -> revision(document), secrets(document));
        assertThat(provider.repositories.find(source)).isInstanceOf(Result.Success.class);
        assertThat(provider.repositories.registeredNames()).doesNotContain(source);
        assertThat(provider.repositories.isPublicRepositoryName(source)).isTrue();
    }

    @Test
    void retainedHandleCannotReadOrPublishAfterItsPublicBindingIsRemoved() {
        AtomicInteger pushes = new AtomicInteger();
        ProxyFixture provider = provider(new AtomicInteger(), pushes);
        OrionDocument document = proxyDocument("material", "file:///material.git");
        provider.proxies.activate(() -> revision(document), secrets(document));
        NativeGitRepository retained = provider.find("proxy/system/material");
        IllegalArgumentException failure = new IllegalArgumentException("reader failed");
        assertThatThrownBy(() -> retained.readFiles(new VcRevision.Absent(), files -> {
            throw failure;
        })).isSameAs(failure);
        assertThat(retained.index().activeAccesses()).isEmpty();
        OrionDocument empty = OrionDocument.withAccessControl(new AccessControl());
        provider.proxies.activate(() -> revision(empty), secrets(empty));

        assertThatThrownBy(retained::refs).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> retained.readFiles(new VcRevision.Absent(), files -> {
            throw new AssertionError("Reader invoked after revocation");
        })).isInstanceOf(IllegalStateException.class).hasMessage("Proxy binding is unavailable");
        assertThatThrownBy(retained.ref("main")::head).isInstanceOf(IllegalStateException.class);
        VcRevision.Stored commitId = new VcRevision.Stored("1".repeat(40));
        for (VcRevision unbound : List.of(new VcRevision.Absent(), commitId)) {
            assertThatThrownBy(() -> retained.ref("main").update(unbound, commitId))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Missing source ref");
        }
        assertThatThrownBy(
                        () -> {
                            FileTestSupport.initialize(retained, "refs/heads/main");
                            try (GitFileAccess fileAccess =
                                    retained.ref("refs/heads/main").open()) {
                                fileAccess.entry("orion.xml").write(new byte[] {1});
                                VcRevision.Stored commit = fileAccess.commit(
                                        new VcChangeDescription(
                                                VcChangeAuthor.EMPTY, "save"));
                                retained.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
                            }
                        })
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> retained.updateRefs(List.of(), true))
                .isInstanceOf(IllegalStateException.class);
        assertThat(pushes).hasValue(0);
    }

    @Test
    void hidesCacheAfterProviderRestartAndAllowsBootstrapToRebindIt(@TempDir Path root) {
        GitStorage backend = GitStorage.file(root, testRuntime.events());
        ProxyFixture original = provider(backend);
        String name = prepare(original, "configuration", remoteSource("orion.xml"));
        ProxyFixture restarted =
                provider(GitStorage.file(root, testRuntime.events()));

        assertUnavailableCache(restarted, name);
        assertThat(prepare(restarted, "configuration", remoteSource("orion.xml"))).isEqualTo(name);
        assertThat(restarted.repositories.find(name)).isInstanceOf(Result.Success.class);
        assertThat(restarted.repositories.registeredNames()).doesNotContain(name);
    }

    @Test
    void failedBootstrapRefreshLeavesNoAccessibleCacheAndAllowsNewAuthentication() {
        GitStorage backend = GitStorage.inMemory(testRuntime.events());
        AtomicInteger refreshes = new AtomicInteger();
        ProxyFixture provider = new ProxyFixture(
                backend, Map.of("OLD_TOKEN", "old", "NEW_TOKEN", "new"),
                (location, transport, repository) -> {
                    if (refreshes.incrementAndGet() == 1) {
                        throw new IllegalStateException("upstream unavailable");
                    }
                },
                (location, transport, repository, received, updates, atomic) -> List.of());
        BootstrapSourceConfig source = remoteHttpSource(
                "git+https://example.test/orion.git", "orion.xml", "env:OLD_TOKEN");

        assertThatThrownBy(() -> prepare(provider, "configuration", source))
                .isInstanceOf(BootstrapGitProxyException.class);
        String name = "bootstrap";
        assertThat(provider.bootstrap.backingExists(name, provider.storage)).isTrue();
        assertUnavailableCache(provider, name);

        BootstrapSourceConfig replacement = remoteHttpSource(
                "git+https://example.test/orion.git", "orion.xml", "env:NEW_TOKEN");
        assertThat(prepare(provider, "configuration", replacement)).isEqualTo("bootstrap-config");
        assertThat(provider.repositories.find("bootstrap-config")).isInstanceOf(Result.Success.class);
        assertThatThrownBy(() -> prepare(provider, "material", source))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap proxy binding configuration conflicts");
    }

    @Test
    void failedSharedRefreshPreservesOriginalBindingAndReleasesTheNewSource() {
        AtomicBoolean failNext = new AtomicBoolean();
        ProxyFixture provider = new ProxyFixture(
                GitStorage.inMemory(testRuntime.events()), Map.of(),
                (location, transport, repository) -> {
                    if (failNext.getAndSet(false)) {
                        throw new IllegalStateException("upstream unavailable");
                    }
                },
                (location, transport, repository, received, updates, atomic) -> List.of());
        String name = prepare(provider, "configuration", remoteSource("orion.xml"));

        NativeGitRepository original = provider.find(name);
        failNext.set(true);
        assertThatThrownBy(() -> prepare(provider, "material", remoteSource("material.p12")))
                .isInstanceOf(BootstrapGitProxyException.class);

        assertThat(provider.find(name)).isSameAs(original);
        BootstrapSourceConfig replacement = remoteSource("material.p12");
        replacement.setLocation("git+file:///material.git");
        String alias = prepare(provider, "material", replacement);
        assertThat(provider.find(alias).repositoryId().name())
                .isEqualTo(MATERIAL_CACHE);
    }

    @Test
    void missingRequiredRefLeavesNoBootstrapBinding() {
        GitStorage backend = GitStorage.inMemory(testRuntime.events());
        ProxyFixture provider = provider(backend);
        BootstrapSourceConfig source = remoteSource("orion.xml");

        assertThatThrownBy(() -> provider.bootstrap.openBootstrap(
                "configuration", source, provider.repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source ref is unavailable: configuration");

        assertUnavailableCache(provider, "bootstrap");
        BootstrapSourceConfig replacement = remoteSource("orion.xml");
        replacement.setLocation("git+file:///replacement.git");
        assertThatThrownBy(() -> provider.bootstrap.openBootstrap(
                "configuration", replacement, provider.repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source ref is unavailable: configuration");
        assertThat(provider.bootstrap.initializeBootstrap(
                "configuration", source, provider.repositories)).isPresent();
        assertThat(provider.repositories.find("bootstrap-config").valueOrFailure("bootstrap").refs()
                .get("refs/heads/main")).isNull();
    }

    @Test
    void missingRequiredPathLeavesNoBootstrapBinding() throws Exception {
        GitStorage backend = GitStorage.inMemory(testRuntime.events());
        BootstrapSourceConfig source = remoteSource("orion.xml");
        String name = "bootstrap";
        ProxyFixture provider = provider(backend);
        NativeGitRepository repository = provider.bootstrap.create(RepositoryName.parse(name), provider.storage)
                    .valueOrFailure("create cache");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("other.xml").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "seed"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        assertThatThrownBy(() -> provider.bootstrap.openBootstrap(
                "configuration", source, provider.repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source path is unavailable: configuration");

        assertUnavailableCache(provider, name);
        BootstrapSourceConfig replacement = remoteSource("orion.xml");
        replacement.setLocation("git+file:///replacement.git");
        assertThatThrownBy(() -> provider.bootstrap.openBootstrap(
                "configuration", replacement, provider.repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source path is unavailable: configuration");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write(new byte[] {2});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "repair"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        provider.bootstrap.openBootstrap("configuration", source, provider.repositories);
        assertThat(repository.refs()).containsKey("refs/heads/main");
    }

    @Test
    void failedSharedSourcePreservesPreviouslyResolvedBinding() throws Exception {
        GitStorage backend = GitStorage.inMemory(testRuntime.events());
        BootstrapSourceConfig configuration = remoteSource("orion.xml");
        String name = "bootstrap";
        ProxyFixture provider = provider(backend);
        {
            NativeGitRepository modifiedRepository = provider.bootstrap.create(
                    RepositoryName.parse(name), provider.storage)
                    .valueOrFailure("create cache");
            FileTestSupport.initialize(modifiedRepository, "main");
            try (GitFileAccess fileAccess =
                    modifiedRepository.ref("main").open()) {
                fileAccess.entry("orion.xml").write(new byte[] {1});
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "seed"));
                modifiedRepository.ref("main").update(fileAccess.baseRevision(), commit);
            }
        }
        GitFile resolved = provider.bootstrap.openBootstrap(
                "configuration", configuration, provider.repositories).orElseThrow();
        CommitId saved = resolved.revision().orElseThrow();
        NativeGitRepository retained = provider.repositories.find("bootstrap-config").valueOrFailure("proxy handle");

        assertThatThrownBy(() -> provider.bootstrap.openBootstrap(
                "material", remoteSource("material.p12"), provider.repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source path is unavailable: material");
        assertThat(provider.repositories.registered(RepositoryName.BOOTSTRAP_MATERIAL_SET)).isEmpty();

        BootstrapSourceConfig material = remoteSource("material.p12");
        material.setLocation("git+file:///material.git");
        assertThat(resolved.read(saved)).containsExactly(1);
        assertThat(resolved.revision()).contains(saved);
        assertThat(provider.bootstrap.initializeBootstrap(
                "material", material, provider.repositories)).isPresent();
        assertThat(provider.find("bootstrap-material-set").repositoryId().name())
                .isEqualTo(MATERIAL_CACHE);
        assertThatThrownBy(() -> provider.bootstrap.openBootstrap(
                "configuration", remoteSource("missing.xml"), provider.repositories))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap source already registered: configuration");
        assertThat(retained.refs().get("refs/heads/main")).isNotNull();
        assertThat(provider.find("bootstrap-config")).isSameAs(retained);
    }

    private static String proxyCacheName(OrionDocument document) {
        GitProxyBinding binding = document.system().proxies().getFirst();
        return GitRepositoryFactory.proxyName(new GitUrl(binding.upstream(document.system()), binding.ref()));
    }

    private static void assertUnavailableCache(ProxyFixture provider, String name) {
        for (String spelling : List.of(name, name.replace("/", "%2F"))) {
            assertThat(provider.repositories.isRegistered(spelling)).isFalse();
            assertThat(provider.repositories.find(spelling)).isInstanceOf(Result.Failure.class);
            assertThatThrownBy(
                            () -> {
                                NativeGitRepository modifiedRepository =
                                        provider.repositories
                                                .find(spelling)
                                                .valueOrFailure("repository");
                                FileTestSupport.initialize(modifiedRepository, "refs/heads/main");
                                try (GitFileAccess fileAccess =
                                        modifiedRepository.ref("refs/heads/main").open()) {
                                    fileAccess.entry("orion.xml").write(new byte[] {1});
                                    VcRevision.Stored commit = fileAccess.commit(
                                            new VcChangeDescription(
                                                    VcChangeAuthor.EMPTY, "save"));
                                    modifiedRepository.ref("refs/heads/main").update(
                                            fileAccess.baseRevision(), commit);
                                }
                            })
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> provider.bootstrap.initializeBootstrap(
                    "configuration", localSource(spelling), provider.repositories))
                    .isInstanceOfAny(IllegalArgumentException.class, IllegalStateException.class);
        }
        assertThat(provider.repositories.registeredNames()).doesNotContain(name);
    }

    private static ProxyFixture provider(GitStorage backend) {
        return new ProxyFixture(
                backend, Map.of(),
                (location, transport, repository) -> { },
                (location, transport, repository, received, updates, atomic) ->
                        Collections.nCopies(updates.size(), true));
    }

    private ProxyFixture provider(
            AtomicInteger refreshes,
            AtomicInteger pushes) {
        return provider(refreshes, pushes, Map.of());
    }

    private ProxyFixture provider(
            AtomicInteger refreshes,
            AtomicInteger pushes,
            Map<String, String> environment) {
        return new ProxyFixture(
                GitStorage.inMemory(testRuntime.events()),
                environment,
                (location, transport, repository) -> refreshes.incrementAndGet(),
                (location, transport, repository, received, updates, atomic) -> {
                    pushes.incrementAndGet();
                    return Collections.nCopies(updates.size(), true);
                });
    }

    private static BootstrapSourceConfig remoteSource(String path) {
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation("git+file:///upstream.git");
        source.setRef("refs/heads/main");
        source.setPath(path);
        source.setAuth(Map.of());
        return source;
    }

    private static BootstrapSourceConfig localSource(String repositoryName) {
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation("local:" + repositoryName);
        source.setRef("refs/heads/main");
        source.setPath("orion.xml");
        source.setAuth(Map.of());
        return source;
    }

    private static BootstrapSourceConfig remoteHttpSource(
            String location,
            String path,
            String credentialReference) {
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation(location);
        source.setRef("refs/heads/main");
        source.setPath(path);
        source.setAuth(Map.of(
                "credentialKind", "token",
                "credential", credentialReference));
        return source;
    }

    private static String prepare(ProxyFixture factory, String id, BootstrapSourceConfig source) {
        factory.bootstrap.initializeBootstrap(id, source, factory.repositories).orElseThrow();
        return switch (id) {
            case "configuration" -> "bootstrap-config";
            case "material" -> "bootstrap-material-set";
            default -> throw new IllegalArgumentException(id);
        };
    }

    private static void activateEmpty(ProxyFixture provider) {
        OrionDocument empty = OrionDocument.withAccessControl(new AccessControl());
        provider.proxies.activate(() -> revision(empty), secrets(empty));
    }

    private static OrionDocumentRevision revision(OrionDocument document) {
        return new OrionDocumentRevision(Result.of(document), new VcRevision.Stored("r" + document.hashCode()));
    }

    private static OrionDocument proxyDocument(String alias, String upstream) {
        var binding = new GitProxyBinding(new RemoteAlias(alias),
                new GitProxyBinding.Direct(URI.create(upstream), GitCredentialKind.NONE, Optional.empty(), Optional.empty()), "main");
        return new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(), Optional.empty(),
                List.of(), List.of(binding), List.of(),
                List.of(), List.of()), List.of());
    }

    private static ConfigurationSecrets secrets(OrionDocument document) {
        return new ConfigurationSecrets(() -> document, new OrionKeyMaterial());
    }
}
