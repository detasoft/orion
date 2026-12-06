package pro.deta.orion.test;

import pro.deta.orion.test.integration.git.FileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcRevision;
import pro.deta.orion.KeyMaterialBootstrap;

import pro.deta.orion.util.VcChangeAuthor;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.KeyMaterialCreation;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.BootstrapContext;
import pro.deta.orion.component.OrionComponent;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.git.s3.S3NativeGitRepositoryFactory;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.lifecycle.OrionApplicationLifecycle;
import pro.deta.orion.auth.DefaultAccessControl;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.test.integration.s3.MinioS3TestServer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.PASSWORD_ENV;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.configureSources;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.materialBytes;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.runtimeComponent;

@Timeout(120)
class S3BootstrapProxyColdStartIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String REF = "refs/heads/bootstrap";
    private static final String CONFIGURATION_PATH = "configuration/orion.xml";
    private static final String MATERIAL_PATH = "keys/server.p12";
    private static final String SECRET_ID = "proxy-cold-start-secret";
    private static final String SECRET_VALUE = "remote encrypted bootstrap credential";

    @TempDir
    Path tempDir;

    @Test
    void hydratesS3ProxyCacheFromRemoteBootstrapWithAnEmptyLocalDirectory() throws Exception {
        Path localRoot = Files.createDirectory(tempDir.resolve("target"));
        BootstrapConfiguration configuration = RuntimeHttpTestSupport.httpOnlyConfiguration(localRoot);
        BootstrapConfiguration upstreamConfiguration = RuntimeHttpTestSupport.httpOnlyConfiguration(
                tempDir.resolve("upstream"));
        try (MinioS3TestServer s3 = MinioS3TestServer.start("orion-proxy-" + UUID.randomUUID())) {
            configuration.getStorage().setLocation("s3://" + s3.bucketName() + "/proxy-cache");
            configuration.getStorage().setEndpoint(s3.endpoint());
            configuration.getStorage().setAuth(Map.of("accessKeyId", s3.accessKeyId(),
                    "secretAccessKey", "env:S3_BOOTSTRAP_SECRET"));
            configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);
            configuration.getBootstrap().getConfiguration().setRef(REF);
            configuration.getBootstrap().getConfiguration().setPath(CONFIGURATION_PATH);
            configuration.getBootstrap().getKeyMaterial().setRef(REF);
            configuration.getBootstrap().getKeyMaterial().setPath(MATERIAL_PATH);
            configuration.getBootstrap().getKeyMaterial().setPassword("env:" + PASSWORD_ENV);
            Map<String, String> environment = new HashMap<>();
            environment.put("S3_BOOTSTRAP_SECRET", s3.secretAccessKey());
            String cacheName;
            byte[] material;
            byte[] loadedConfiguration;
            byte[] marker = "upstream change after cold start".getBytes(StandardCharsets.UTF_8);
            String refreshedRevision;
            try (RuntimeHttpTestSupport.StartedOrion upstream = RuntimeHttpTestSupport.start(upstreamConfiguration)) {
                environment.putAll(configureSources(tempDir, configuration, upstream, "http"));
                InMemoryBlobStorage materialStore = new InMemoryBlobStorage(
                                materialBytes(configuration,
                        environment),
                                false,
                                testRuntime.events());
                byte[] payload = "preseeded proxy server identity".getBytes(StandardCharsets.UTF_8);
                String signingKeyId;
                byte[] signature;
                byte[] xml;
                try (OrionKeyMaterial seeded = TestServerIdentityMaterial.openMaterial(
                        configuration, environment, materialStore)) {
                    KeyMaterialId active = KeyMaterialBootstrap.signingMaterial(
                            configuration.getBootstrap().getKeyMaterial()).active();
                    signingKeyId = active.alias();
                    signature = seeded.sign(active, payload);
                    OrionDocument document = OrionDocument.withAccessControl(
                            DefaultAccessControl.create("proxy-cold-start-password-hash"));
                    ConfigurationSecrets secrets = new ConfigurationSecrets(() -> document, seeded);
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    OrionDocumentCodec.write(secrets.createSystem(document, SECRET_ID, SECRET_VALUE.toCharArray()), output);
                    xml = output.toByteArray();
                }
                material = materialStore.readBytes(new VcRevision.Latest());
                NativeGitRepository repository = upstream.repositoryProvider().create("bootstrap-inputs")
                        .valueOrFailure("seed remote bootstrap repository");
                FileTestSupport.initialize(repository, REF);
                try (GitFileAccess access = repository.files().open(repository.index().resolve(repository.ref(REF)))) {
                    access.write(CONFIGURATION_PATH, xml);
                    access.write(MATERIAL_PATH, material);
                    repository.refUpdate(
                            repository.ref(REF),
                            access.revision(),
                            access.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "Seed remote bootstrap inputs")));
                }

                try (NativeGitRepositoryProvider empty = S3NativeGitRepositoryFactory.repositories(
                        configuration.getStorage().getLocation(), configuration.getStorage().getEndpoint(),
                        configuration.getStorage().getAuth(), environment, testRuntime.events())) {
                    assertThat(empty.repositoryNames()).isEmpty();
                }
                assertThat(localRoot).isEmptyDirectory();
                pro.deta.orion.event.OrionEventManager bootstrapEvents1 =
                        new pro.deta.orion.event.OrionEventManager();
                try (BootstrapContext bootstrap = BootstrapContext.open(configuration, environment,
                        new KeyMaterialCreation(false), bootstrapEvents1)) {
                    assertThat(bootstrap.signingMaterial().active().alias()).isEqualTo(signingKeyId);
                    assertThat(bootstrap.keyMaterial().verify(bootstrap.signingMaterial().active(),
                            payload, signature)).isTrue();
                    cacheName = bootstrap.repositoryFactory()
                            .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE).orElseThrow();
                    assertThat(bootstrap.repositoryFactory()
                            .bootstrapRepositoryName(NativeGitRepositoryFactory.MATERIAL_SOURCE)).contains(cacheName);
                    OrionComponent component = runtimeComponent(configuration, bootstrap, bootstrapEvents1);
                    OrionApplicationLifecycle lifecycle = component.orionApplicationLifecycle();
                    try {
                        assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                        lifecycle.waitForStarting();
                        loadedConfiguration =
                                TestRuntimeBootstrap.configurationXml(
                                        component.configurationEditor());
                        OrionDocument loaded = OrionDocumentCodec.read(new ByteArrayInputStream(loadedConfiguration));
                        ConfigurationSecrets secrets = new ConfigurationSecrets(() -> loaded,
                                bootstrap.keyMaterial());
                        assertThat(secrets.resolveSystem(SECRET_ID)).isEqualTo(SECRET_VALUE.toCharArray());
                        assertThat(bootstrap.repositoryProvider().repositoryNames()).doesNotContain(cacheName);
                        NativeGitRepository cache = bootstrap.repositoryProvider().openForRead(cacheName)
                                .valueOrFailure("hydrated S3 proxy cache");
                        assertThat(
                                        cache.files()
                                                .<byte[], Exception>read(
                                                        cache.index().resolve(cache.ref(REF)),
                                                        file -> file.readBytes(MATERIAL_PATH)))
                                .isEqualTo(material);
                        String initialRevision = cache.refs().get(REF);
                        FileTestSupport.initialize(repository, REF);
                        try (GitFileAccess access = repository.files().open(repository.index().resolve(repository.ref(REF)))) {
                            access.write("marker.txt", marker);
                            repository.refUpdate(
                                    repository.ref(REF),
                                    access.revision(),
                                    access.commit(
                                            new VcChangeDescription(
                                                    VcChangeAuthor.EMPTY,
                                                    "Change upstream after cold start")));
                        }

                        refreshedRevision = repository.refs().get(REF);
                        assertThat(refreshedRevision).isNotEqualTo(initialRevision);
                        bootstrap.repositoryProvider().openForRead(cacheName).valueOrFailure("refresh S3 proxy cache");
                        assertThat(
                                        cache.files()
                                                .<byte[], Exception>read(
                                                        cache.index().resolve(cache.ref(REF)),
                                                        file -> file.readBytes("marker.txt")))
                                .isEqualTo(marker);
                        assertThat(cache.refs()).containsEntry(REF, refreshedRevision);
                    } finally {
                        lifecycle.shutdownApplication();
                        lifecycle.waitForShutdown();
                    }
                }
            }
            try (NativeGitRepositoryProvider reopened = S3NativeGitRepositoryFactory.repositories(
                    configuration.getStorage().getLocation(), configuration.getStorage().getEndpoint(),
                    configuration.getStorage().getAuth(), environment, testRuntime.events())) {
                NativeGitRepository persisted = reopened.find(cacheName).valueOrFailure("persisted S3 proxy cache");
                assertThat(
                                persisted
                                        .files()
                                        .<byte[], Exception>read(
                                                persisted.index().resolve(persisted.ref(REF)),
                                                file -> file.readBytes(CONFIGURATION_PATH)))
                        .isEqualTo(loadedConfiguration);
                assertThat(
                                persisted
                                        .files()
                                        .<byte[], Exception>read(
                                                persisted.index().resolve(persisted.ref(REF)),
                                                file -> file.readBytes(MATERIAL_PATH)))
                        .isEqualTo(material);
                assertThat(
                                persisted
                                        .files()
                                        .<byte[], Exception>read(
                                                persisted.index().resolve(persisted.ref(REF)),
                                                file -> file.readBytes("marker.txt")))
                        .isEqualTo(marker);
                assertThat(persisted.refs()).containsEntry(REF, refreshedRevision);
            }
        }
    }
}
