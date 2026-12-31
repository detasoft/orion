package pro.deta.orion.test;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.SshCredentials;
import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.BootstrapContext;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.config.OrionVersionedConfigurationStorage;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.client.HostKeyRejectedException;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialConstants;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeySpec;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.proxy.GitProxyConfiguration;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.util.ConfigurationContext;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.security.KeyPairGenerator;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static pro.deta.orion.test.RemoteBootstrapTestSupport.cacheName;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.PASSWORD_ENV;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.configureSources;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.materialBytes;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.runtimeComponent;
import pro.deta.orion.test.integration.git.FileTestSupport;

class BootstrapProxyTransportIT {
    private static final String REF = "refs/heads/main";

    @TempDir
    Path tempDir;

    @Test
    void sshPeerAndProxyFetchWithANamedClientKey() throws Exception {
        BootstrapConfiguration server = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("upstream"), config -> config.getTransport().getSsh().setEnabled(true));
        BootstrapConfiguration client = RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("client"));
        try (RuntimeHttpTestSupport.StartedOrion upstream = RuntimeHttpTestSupport.start(server);
             TestServerIdentityMaterial identity = TestServerIdentityMaterial.open(client);
             GitRepositoryFactory factory = new GitRepositoryFactory(
                     tempDir.resolve("cache"), new OrionEventManager(), Map.of())) {
            OrionKeyMaterial material = identity.material();
            KeyMaterialId key = material.generate("deploy",
                    KeySpec.of(Set.of(KeyMaterialPurpose.SSH_CLIENT),
                            KeyMaterialAlgorithm.RSA, KeyMaterialConstants.RSA_KEY_SIZE_BITS));
            TestBearerTokens.enrollRootKey(upstream.accessControlService(),
                    upstream.component().configurationEditor(), material.read(key).keyPair());
            NativeGitRepository origin = RemoteBootstrapTestSupport.registerInputs(upstream);
            FileTestSupport.initialize(origin, REF);
            Set<String> hosts = new HashSet<>();
            for (KeyPair host : upstream.identity().material().sshHostKeyPairs(List.of())) {
                hosts.add(PublicKeyEntry.toString(host.getPublic()));
            }

            SshCredentials credentials = SshCredentials.kms(
                    material, new KeyMaterialId("deploy", 0), hosts);
            String url = "ssh://root@localhost:" + upstream.sshPort() + "/bootstrap-inputs.git";
            GitRepository peer = factory.create(url, credentials).valueOrFailure("create SSH peer");
            try (NativeGitRepository local = factory.create("local:copy").valueOrFailure("create local")) {
                RefId branch = new RefId(REF);
                assertThat(local.pull(peer, branch, branch).toHex()).isEqualTo(origin.refs().get(REF));
            }
            try (NativeGitRepository proxy = factory.createProxy("proxy://git+" + url, credentials)
                    .valueOrFailure("create proxy")) {
                proxy.refresh();
                assertThat(proxy.refs()).containsEntry(REF, origin.refs().get(REF));
            }
        }
    }

    @Test
    void sshProxyFetchesOnlyFromATrustedHost() throws Exception {
        BootstrapConfiguration server = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("upstream"), config -> config.getTransport().getSsh().setEnabled(true));
        try (RuntimeHttpTestSupport.StartedOrion upstream = RuntimeHttpTestSupport.start(server);
             GitRepositoryFactory factory = new GitRepositoryFactory(
                     tempDir.resolve("cache"), new OrionEventManager(), Map.of());
             GitRepositories repositories = new GitRepositories()) {
            BootstrapConfiguration config = new BootstrapConfiguration();
            configureSources(tempDir, config, upstream, "ssh");
            BootstrapSourceConfig source = config.getBootstrap().getConfiguration();
            String url = "proxy://" + source.getLocation();
            Path keyFile = Path.of(URI.create(source.getAuth().get("credential")));
            Credentials.Source<char[]> key = () -> Files.readString(keyFile).toCharArray();
            Set<String> hosts = Set.copyOf(source.getAuth().get("knownHosts").lines().toList());
            NativeGitRepository origin = RemoteBootstrapTestSupport.registerInputs(upstream);
            FileTestSupport.initialize(origin, REF);

            NativeGitRepository trusted = factory.createProxy(url,
                    SshCredentials.privateKey(key, hosts))
                    .valueOrFailure("create trusted proxy");
            repositories.register("trusted", trusted);
            trusted.refresh();
            assertThat(trusted.refs()).containsEntry(REF, origin.refs().get(REF));

            String other = PublicKeyEntry.toString(
                    KeyPairGenerator.getInstance("RSA").generateKeyPair().getPublic());
            SshCredentials wrongHost = SshCredentials.privateKey(key, Set.of(other));
            NativeGitRepository untrusted = factory.createProxy(url, wrongHost)
                    .valueOrFailure("create untrusted proxy");
            repositories.register("untrusted", untrusted);
            assertThatThrownBy(untrusted::refresh).cause().hasCauseInstanceOf(HostKeyRejectedException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "ssh"})
    void resolvesRefreshesAndPublishesThroughNativeUpstream(String transport) throws Exception {
        BootstrapConfiguration upstreamConfiguration = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("upstream"), config -> config.getTransport().getSsh().setEnabled(true));
        BootstrapConfiguration configuration = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("proxy"));
        configuration.getBootstrap().getKeyMaterial().setPassword("env:" + PASSWORD_ENV);

        var upstream = RuntimeHttpTestSupport.start(upstreamConfiguration);
        boolean stopped = false;
        try {
            Map<String, String> environment = configureSources(tempDir, configuration, upstream, transport);
            NativeGitRepository repository = RemoteBootstrapTestSupport.registerInputs(upstream);
            OrionConfigurationEditor editor = upstream.component().configurationEditor();
            byte[] originalConfiguration = TestRuntimeBootstrap.configurationXml(editor);
            FileTestSupport.initialize(repository, REF);
            try (GitFileAccess fileAccess = repository.ref(REF).open()) {
                fileAccess.entry("orion.xml").write(originalConfiguration);
                fileAccess.entry("material.p12").write(materialBytes(configuration, environment));
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "bootstrap inputs"));
                repository.ref(REF).update(fileAccess.baseRevision(), commit);
            }

            try (GitStorage probeStorage = GitStorage.file(
                            new ConfigurationContext(upstreamConfiguration).getFileGitStoragePath(),
                            new pro.deta.orion.event.OrionEventManager());
                 GitRepositoryFactory factory = new GitRepositoryFactory(probeStorage, environment);
                 GitRepositories probe = new GitRepositories()) {
                factory.openBootstrap(BootstrapSource.CONFIGURATION,
                        configuration.getBootstrap().getConfiguration(), probe).orElseThrow();
                String upstreamCache = probe.find("bootstrap-config")
                        .valueOrFailure("bootstrap-config").repositoryId().name();
                assertThat(probe.isPublicRepositoryName(upstreamCache)).isFalse();
                assertCacheIsNotRoutable(configuration, environment, upstreamCache);
                ConfigurationSecrets secrets = new ConfigurationSecrets(
                        () -> editor.current().result().valueOrFailure("Cannot read upstream configuration"),
                        upstream.identity().material());
                new GitProxyConfiguration(factory, probe).activate(editor::current, secrets);
                assertCacheIsNotRoutable(configuration, environment, upstreamCache);

                byte[] payload = bytes("bootstrap identity survives restart");
                byte[] signature;
                pro.deta.orion.event.OrionEventManager bootstrapEvents1 =
                        new pro.deta.orion.event.OrionEventManager();
                try (BootstrapContext bootstrap =
                        BootstrapContext.open(configuration, environment, false, bootstrapEvents1)) {
                    var provider = bootstrap.repositoryProvider();
                    String cache = cacheName(bootstrap, "bootstrap-config");
                    assertThat(cacheName(bootstrap, "bootstrap-material-set")).isEqualTo(cache);
                    assertThat(provider.registeredNames()).doesNotContain(cache);
                    signature = bootstrap.keyMaterial().sign(TestServerIdentityMaterial.signingKey(bootstrap), payload);

                    NativeGitRepository retained = provider.find("bootstrap-config").valueOrFailure("bootstrap handle");
                    var component = runtimeComponent(configuration, bootstrap, bootstrapEvents1);
                    var lifecycle = component.orionApplicationLifecycle();
                    try {
                        assertThat(lifecycle.runApplication())
                                .isEqualTo(RUNNING);
                        OrionDocument current = component.configurationEditor().current().result()
                                .valueOrFailure("Cannot read configuration document");
                        assertThat(cache).isEqualTo("bootstrap");
                        assertThat(current.system().proxies()).isEmpty();
                        assertThat(current.system().secrets()).isEmpty();
                        assertThat(provider.registeredNames()).doesNotContain(cache);
                        assertThat(provider.isPublicRepositoryName(cache)).isFalse();

                        ByteArrayOutputStream xml = new ByteArrayOutputStream();
                        OrionDocumentCodec.write(current, xml);
                        byte[] updatedConfiguration = bytes(xml.toString(StandardCharsets.UTF_8) + "\n");
                        FileTestSupport.initialize(repository, REF);
                        try (GitFileAccess fileAccess =
                                repository.ref(REF).open()) {
                            fileAccess.entry("orion.xml").write(updatedConfiguration);
                            VcRevision.Stored commit = fileAccess.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "upstream edit"));
                            repository.ref(REF).update(fileAccess.baseRevision(), commit);
                        }

                        provider.find("bootstrap-config").valueOrFailure("refreshed proxy");
                        assertThat(
                                        retained.ref(REF).<byte[], Exception>read(
                                                        file -> file.entry("orion.xml").readBytes()))
                                .isEqualTo(updatedConfiguration);

                        Path credentialFile = Path.of(URI.create(configuration.getBootstrap()
                                .getConfiguration().getAuth().get("credential")));
                        String external = Files.readString(credentialFile);
                        Files.writeString(credentialFile, "invalid-external-credential");
                        try {
                            assertThatThrownBy(() -> provider.find("bootstrap-config"))
                                    .isInstanceOf(IllegalStateException.class);
                            assertThatThrownBy(
                                            () ->
                                                    BootstrapContext.open(
                                                            configuration,
                                                            environment,
                                                            false, new pro.deta.orion.event
                                                                    .OrionEventManager()))
                                    .isInstanceOf(IllegalStateException.class)
                                    .hasMessage("Bootstrap inputs are unavailable or invalid");
                        } finally {
                            Files.writeString(credentialFile, external);
                        }

                        configureSources(tempDir, configuration, upstream, transport);
                        provider.find("bootstrap-config").valueOrFailure("rotated credential");

                        FileTestSupport.initialize(retained, REF);
                        try (GitFileAccess fileAccess = retained.ref(REF).open()) {
                            fileAccess.entry("marker.txt").write(bytes("proxy edit"));
                            VcRevision.Stored commit = fileAccess.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "proxy edit"));
                            retained.ref(REF).update(fileAccess.baseRevision(), commit);
                        }

                        assertThat(
                                        repository.ref(REF).<byte[], Exception>read(
                                                        file -> file.entry("marker.txt").readBytes()))
                                .isEqualTo(bytes("proxy edit"));

                        var stale = FileTestSupport.prepared(retained, REF, "stale candidate",
                                VcChangeAuthor.EMPTY, fileAccess -> {
                            fileAccess.entry("marker.txt").write(bytes("stale edit"));
                            return null;
                        });
                        FileTestSupport.initialize(repository, REF);
                        try (GitFileAccess fileAccess =
                                repository.ref(REF).open()) {
                            fileAccess.entry("marker.txt").write(bytes("concurrent upstream edit"));
                            VcRevision.Stored commit = fileAccess.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "concurrent edit"));
                            repository.ref(REF).update(fileAccess.baseRevision(), commit);
                        }

                        String upstreamRevision = repository.refs().get(REF);
                        assertThat(retained.publishPack(stale.pack(), stale.refUpdates(), true,
                                GitNativeRepositoryAccessHook.ALLOW_ALL))
                                .extracting(RefUpdateResult::status)
                                .containsExactly(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
                        assertThat(repository.refs()).containsEntry(REF, upstreamRevision);
                        assertThat(
                                        repository.ref(REF).<byte[], Exception>read(
                                                        file -> file.entry("marker.txt").readBytes()))
                                .isEqualTo(bytes("concurrent upstream edit"));
                    } finally {
                        lifecycle.shutdownApplication();
                    }
                }

                pro.deta.orion.event.OrionEventManager bootstrapEvents2 =
                        new pro.deta.orion.event.OrionEventManager();
                try (BootstrapContext restarted =
                        BootstrapContext.open(configuration, environment, false, bootstrapEvents2)) {
                    assertThat(restarted.keyMaterial().verify(TestServerIdentityMaterial.signingKey(restarted),
                            payload, signature)).isTrue();
                    String cache = cacheName(restarted, "bootstrap-config");
                    var provider = restarted.repositoryProvider();
                    OrionVersionedConfigurationStorage storage = restarted.configurationStorage();
                    VcRevision before = storage.load().revision();
                    var component = runtimeComponent(configuration, restarted, bootstrapEvents2);
                    var lifecycle = component.orionApplicationLifecycle();
                    try {
                        assertThat(lifecycle.runApplication())
                                .isEqualTo(RUNNING);
                        assertThat(storage.load().revision()).isEqualTo(before);
                        assertThat(provider.find("bootstrap-config")).isNotNull();
                        stopped = true;
                        upstream.close();
                        assertThatThrownBy(() -> restarted.repositoryProvider().find("bootstrap-config"))
                                .isInstanceOf(IllegalStateException.class);
                        assertThatThrownBy(
                                        () ->
                                                BootstrapContext.open(
                                                        configuration,
                                                        environment,
                                                        false, new pro.deta.orion.event
                                                                .OrionEventManager()))
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessage("Bootstrap inputs are unavailable or invalid");
                    } finally {
                        lifecycle.shutdownApplication();
                    }
                }
            }
        } finally {
            if (!stopped) {
                upstream.close();
            }
        }
    }

    private static void assertCacheIsNotRoutable(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            String cache) {
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation(configuration.getBootstrap().getConfiguration().getLocation()
                .replace("bootstrap-inputs.git", cache + ".git"));
        source.setAuth(configuration.getBootstrap().getConfiguration().getAuth());
        source.setPath("orion.xml");
        try (GitStorage storage = GitStorage.inMemory(new pro.deta.orion.event.OrionEventManager());
             GitRepositoryFactory factory = new GitRepositoryFactory(storage, environment);
             GitRepositories repositories = new GitRepositories()) {
            assertThatThrownBy(() -> factory.openBootstrap(
                    BootstrapSource.CONFIGURATION, source, repositories))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Remote Git bootstrap failed during upstream discovery");
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
