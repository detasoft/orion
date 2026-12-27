package pro.deta.orion.test;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.BootstrapContext;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.config.OrionVersionedConfigurationStorage;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.proxy.GitProxyConfiguration;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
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
import java.util.Map;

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

    @ParameterizedTest
    @ValueSource(strings = {"http", "ssh"})
    void resolvesRefreshesAndPublishesThroughNativeUpstream(String transport) throws Exception {
        BootstrapConfiguration upstreamConfiguration = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("upstream"), config -> config.getTransport().getSsh().setEnabled(true));
        BootstrapConfiguration configuration = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("proxy"));
        configuration.getBootstrap().getKeyMaterial().setPassword("env:" + PASSWORD_ENV);
        configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);

        var upstream = RuntimeHttpTestSupport.start(upstreamConfiguration);
        boolean stopped = false;
        try {
            Map<String, String> environment = configureSources(tempDir, configuration, upstream, transport);
            NativeGitRepository repository = RemoteBootstrapTestSupport.registerInputs(upstream.repositoryProvider());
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

            try (GitRepositories probe = GitRepositories.empty(
                    GitStorage.file(
                            new ConfigurationContext(upstreamConfiguration).getFileGitStoragePath(),
                            new pro.deta.orion.event.OrionEventManager()))) {
                GitRepositoryFactory upstreamProvider = new GitRepositoryFactory(probe, environment);
                upstreamProvider.resolveBootstrap(GitRepositoryFactory.CONFIGURATION_SOURCE,
                        configuration.getBootstrap().getConfiguration(), false, probe::register).orElseThrow();
                String upstreamCache = probe.retained("bootstrap-config").repositoryId().name();
                assertThat(probe.isPublicRepositoryName(upstreamCache)).isFalse();
                assertCacheIsNotRoutable(configuration, environment, upstreamCache);
                ConfigurationSecrets secrets = new ConfigurationSecrets(
                        () -> editor.current().result().valueOrFailure("Cannot read upstream configuration"),
                        upstream.identity().material());
                new GitProxyConfiguration(upstreamProvider, probe).activate(editor::current, secrets);
                assertCacheIsNotRoutable(configuration, environment, upstreamCache);

                byte[] payload = bytes("bootstrap identity survives restart");
                byte[] signature;
                pro.deta.orion.event.OrionEventManager bootstrapEvents1 =
                        new pro.deta.orion.event.OrionEventManager();
                try (BootstrapContext bootstrap =
                        BootstrapContext.open(configuration, environment, false, bootstrapEvents1)) {
                    var provider = bootstrap.repositoryProvider();
                    String cache = bootstrap.repositoryProvider()
                            .retained("bootstrap-config").repositoryId().name();
                    assertThat(bootstrap.repositoryProvider()
                            .retained("bootstrap-material-set").repositoryId().name()).isEqualTo(cache);
                    assertThat(provider.registeredProjects()).doesNotContain(cache);
                    signature = bootstrap.keyMaterial().sign(bootstrap.keyMaterial().signingKey(), payload);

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
                        assertThat(provider.registeredProjects()).doesNotContain(cache);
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
                        assertThat(provider.publishPack("bootstrap-config", stale.pack(), stale.refUpdates(), true,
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
                    assertThat(restarted.keyMaterial().verify(restarted.keyMaterial().signingKey(),
                            payload, signature)).isTrue();
                    String cache = restarted.repositoryProvider()
                            .retained("bootstrap-config").repositoryId().name();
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
        try (GitRepositories repositories = GitRepositories.inMemory(new pro.deta.orion.event.OrionEventManager())) {
            GitRepositoryFactory client = new GitRepositoryFactory(repositories, environment);
            assertThatThrownBy(() -> client.resolveBootstrap(
                    GitRepositoryFactory.CONFIGURATION_SOURCE, source, false, repositories::register))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Remote Git bootstrap failed during upstream discovery");
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
