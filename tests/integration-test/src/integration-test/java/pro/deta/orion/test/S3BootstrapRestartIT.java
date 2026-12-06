package pro.deta.orion.test;

import pro.deta.orion.test.integration.git.FileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcRevision;
import pro.deta.orion.KeyMaterialBootstrap;

import pro.deta.orion.util.VcChangeAuthor;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.KeyMaterialCreation;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.BootstrapContext;
import pro.deta.orion.component.OrionComponent;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.s3.S3NativeGitRepositoryFactory;
import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.lifecycle.OrionApplicationLifecycle;
import pro.deta.orion.auth.DefaultAccessControl;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.test.integration.s3.MinioS3TestServer;
import pro.deta.orion.config.OrionDocumentRevision;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.assertThat;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.PASSWORD_ENV;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.materialBytes;
import static pro.deta.orion.test.RemoteBootstrapTestSupport.runtimeComponent;

@Timeout(120)
class S3BootstrapRestartIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String SECRET_ID = "stateless-restart-secret";
    private static final String SECRET_VALUE = "persisted encrypted bootstrap credential";
    private static final String CONFIGURATION_REF = "refs/heads/bootstrap-config";
    private static final String MATERIAL_REF = "refs/heads/bootstrap-material";
    private static final String CONFIGURATION_PATH = "configuration/orion.xml";
    private static final String MATERIAL_PATH = "keys/server.p12";

    @TempDir
    Path tempDir;

    @Test
    void startsFromPreseededS3WithAnEmptyLocalDirectory() throws Exception {
        try (MinioS3TestServer s3 = MinioS3TestServer.start("orion-bootstrap-" + UUID.randomUUID())) {
            Map<String, String> environment = Map.of(
                    PASSWORD_ENV, "bootstrap-test-password", "S3_BOOTSTRAP_SECRET", s3.secretAccessKey());
            BootstrapConfiguration configuration = configuration(s3, tempDir);
            configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);
            InMemoryBlobStorage materialStore = new InMemoryBlobStorage(
                            materialBytes(configuration, environment), false, testRuntime.events());
            byte[] payload = "preseeded S3 server identity".getBytes(StandardCharsets.UTF_8);
            byte[] signature;
            String signingKeyId;
            byte[] xml;
            try (OrionKeyMaterial material = TestServerIdentityMaterial.openMaterial(
                    configuration, environment, materialStore)) {
                KeyMaterialId active = KeyMaterialBootstrap.signingMaterial(
                        configuration.getBootstrap().getKeyMaterial()).active();
                signingKeyId = active.alias();
                signature = material.sign(active, payload);
                OrionDocument document = OrionDocument.withAccessControl(
                        DefaultAccessControl.create("cold-start-test-password-hash"));
                ConfigurationSecrets secrets = new ConfigurationSecrets(() -> document,
                        material);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                OrionDocumentCodec.write(secrets.createSystem(document, SECRET_ID, SECRET_VALUE.toCharArray()), output);
                xml = output.toByteArray();
            }
            byte[] material = materialStore.readBytes(new VcRevision.Latest());
            Map<String, String> refs;
            try (NativeGitRepositoryProvider provider = S3NativeGitRepositoryFactory.repositories(
                    configuration.getStorage().getLocation(), configuration.getStorage().getEndpoint(),
                    configuration.getStorage().getAuth(), environment, testRuntime.events())) {
                NativeGitRepository repository = provider.create("orion").valueOrFailure("seed S3 bootstrap");
                FileTestSupport.initialize(repository, CONFIGURATION_REF);
                try (GitFileAccess access =
                        repository.files().open(repository.index().resolve(repository.ref(CONFIGURATION_REF)))) {
                    access.write(CONFIGURATION_PATH, xml);
                    repository.refUpdate(
                            repository.ref(CONFIGURATION_REF),
                            access.revision(),
                            access.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "Seed bootstrap configuration")));
                }

                FileTestSupport.initialize(repository, MATERIAL_REF);
                try (GitFileAccess access = repository.files().open(repository.index().resolve(repository.ref(MATERIAL_REF)))) {
                    access.write(MATERIAL_PATH, material);
                    repository.refUpdate(
                            repository.ref(MATERIAL_REF),
                            access.revision(),
                            access.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "Seed bootstrap key material")));
                }

                refs = Map.copyOf(repository.refs());
            }

            assertThat(tempDir).isEmptyDirectory();
            pro.deta.orion.event.OrionEventManager bootstrapEvents1 =
                    new pro.deta.orion.event.OrionEventManager();
            try (BootstrapContext bootstrap = BootstrapContext.open(configuration, environment,
                    new KeyMaterialCreation(false), bootstrapEvents1)) {

                assertThat(bootstrap.signingMaterial().active().alias()).isEqualTo(signingKeyId);
                assertThat(bootstrap.keyMaterial().verify(bootstrap.signingMaterial().active(),
                        payload, signature)).isTrue();
                OrionComponent component = runtimeComponent(configuration, bootstrap, bootstrapEvents1);
                OrionApplicationLifecycle lifecycle = component.orionApplicationLifecycle();
                try {
                    assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                    lifecycle.waitForStarting();
                    OrionDocument loaded =
                            OrionDocumentCodec.read(
                                    new ByteArrayInputStream(
                                            TestRuntimeBootstrap.configurationXml(
                                                    component.configurationEditor())));
                    ConfigurationSecrets secrets = new ConfigurationSecrets(() -> loaded,
                            bootstrap.keyMaterial());
                    assertThat(secrets.resolveSystem(SECRET_ID)).isEqualTo(SECRET_VALUE.toCharArray());
                    NativeGitRepository repository = bootstrap.repositoryProvider().find("orion")
                            .valueOrFailure("loaded S3 bootstrap repository");
                    assertThat(
                                    repository
                                            .files()
                                            .<byte[], Exception>read(
                                                    repository.index().resolve(repository.ref(MATERIAL_REF)),
                                                    file -> file.readBytes(MATERIAL_PATH)))
                            .isEqualTo(material);
                    assertThat(repository.refs()).containsEntry(MATERIAL_REF, refs.get(MATERIAL_REF));
                } finally {
                    lifecycle.shutdownApplication();
                    lifecycle.waitForShutdown();
                }
            }
        }
    }

    @Test
    void restartsFromS3WithAnEmptyLocalDirectoryAndCreationDisabled() throws Exception {
        try (MinioS3TestServer s3 = MinioS3TestServer.start("orion-bootstrap-" + UUID.randomUUID())) {
            Map<String, String> environment = Map.of(
                    PASSWORD_ENV, "bootstrap-test-password", "S3_BOOTSTRAP_SECRET", s3.secretAccessKey());
            byte[] payload = "stateless server identity".getBytes(StandardCharsets.UTF_8);
            byte[] signature;
            String signingKeyId;
            List<String> hostKeys = new ArrayList<>();
            byte[] savedConfiguration;
            byte[] savedMaterial;
            Map<String, String> savedRefs;

            Path firstRoot = Files.createDirectory(tempDir.resolve("first"));
            BootstrapConfiguration first = configuration(s3, firstRoot);
            first.getBootstrap().getConfiguration().setCreateDefaultIfMissing(true);
            pro.deta.orion.event.OrionEventManager bootstrapEvents2 =
                    new pro.deta.orion.event.OrionEventManager();
            try (BootstrapContext bootstrap = BootstrapContext.open(first, environment,
                    new KeyMaterialCreation(true), bootstrapEvents2)) {
                OrionComponent component = runtimeComponent(first, bootstrap, bootstrapEvents2);
                OrionApplicationLifecycle lifecycle = component.orionApplicationLifecycle();
                try {
                    assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                    lifecycle.waitForStarting();
                    OrionDocumentRevision current = component.configurationEditor().current();
                    OrionDocument document = current.result()
                            .valueOrFailure("Cannot read configuration document");
                    ConfigurationSecrets secrets = new ConfigurationSecrets(() -> document,
                            bootstrap.keyMaterial());
                    OrionDocument updated = secrets.createSystem(document, SECRET_ID, SECRET_VALUE.toCharArray());
                    TestRuntimeBootstrap.updateConfiguration(
                            component,
                            current.revision(),
                            new pro.deta.orion.internal.ChangeMetadata(
                                    UserEmail.EMPTY, "Persist stateless bootstrap secret"),
                            ignored -> updated);
                    savedConfiguration =
                            TestRuntimeBootstrap.configurationXml(
                                    component.configurationEditor());
                    assertThat(new String(savedConfiguration, StandardCharsets.UTF_8))
                            .contains(SECRET_ID).doesNotContain(SECRET_VALUE);
                    NativeGitRepository repository = bootstrap.repositoryProvider().find("orion")
                            .valueOrFailure("S3 bootstrap repository");
                    savedMaterial =
                            repository
                                    .files()
                                    .read(
                                            repository
                                                    .index()
                                                    .resolve(repository.ref(MATERIAL_REF)),
                                            file -> file.readBytes(MATERIAL_PATH));
                    savedRefs = Map.copyOf(repository.refs());
                    assertThat(savedRefs).containsKeys(CONFIGURATION_REF, MATERIAL_REF);
                    signingKeyId = bootstrap.signingMaterial().active().alias();
                    signature = bootstrap.keyMaterial().sign(bootstrap.signingMaterial().active(), payload);
                    for (KeyPair pair : bootstrap.sshHostKeys(List.of()).loadKeys(null)) {
                        hostKeys.add(PublicKeyEntry.toString(pair.getPublic()));
                    }
                    assertThat(hostKeys).isNotEmpty();
                } finally {
                    lifecycle.shutdownApplication();
                    lifecycle.waitForShutdown();
                }
            }

            try (Stream<Path> paths = Files.walk(firstRoot)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
            assertThat(firstRoot).doesNotExist();
            Path freshRoot = Files.createDirectory(tempDir.resolve("restarted"));
            assertThat(freshRoot).isEmptyDirectory();
            BootstrapConfiguration restarted = configuration(s3, freshRoot);
            restarted.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);
            pro.deta.orion.event.OrionEventManager bootstrapEvents3 =
                    new pro.deta.orion.event.OrionEventManager();
            try (BootstrapContext bootstrap = BootstrapContext.open(restarted, environment,
                    new KeyMaterialCreation(false), bootstrapEvents3)) {

                assertThat(bootstrap.signingMaterial().active().alias()).isEqualTo(signingKeyId);
                assertThat(bootstrap.keyMaterial().verify(bootstrap.signingMaterial().active(),
                        payload, signature)).isTrue();
                assertThat(bootstrap.sshHostKeys(List.of()).loadKeys(null))
                        .extracting(pair -> PublicKeyEntry.toString(pair.getPublic()))
                        .containsExactlyElementsOf(hostKeys);

                OrionComponent component = runtimeComponent(restarted, bootstrap, bootstrapEvents3);
                OrionApplicationLifecycle lifecycle = component.orionApplicationLifecycle();
                try {
                    assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                    lifecycle.waitForStarting();
                    byte[] loadedConfiguration =
                            TestRuntimeBootstrap.configurationXml(
                                    component.configurationEditor());
                    assertThat(loadedConfiguration).isEqualTo(savedConfiguration);
                    OrionDocument loaded = OrionDocumentCodec.read(new ByteArrayInputStream(loadedConfiguration));
                    ConfigurationSecrets secrets = new ConfigurationSecrets(() -> loaded,
                            bootstrap.keyMaterial());
                    assertThat(secrets.resolveSystem(SECRET_ID)).isEqualTo(SECRET_VALUE.toCharArray());
                    NativeGitRepository repository = bootstrap.repositoryProvider().find("orion")
                            .valueOrFailure("reopened S3 bootstrap repository");
                    assertThat(
                                    repository
                                            .files()
                                            .<byte[], Exception>read(
                                                    repository.index().resolve(repository.ref(MATERIAL_REF)),
                                                    file -> file.readBytes(MATERIAL_PATH)))
                            .isEqualTo(savedMaterial);
                    assertThat(repository.refs()).isEqualTo(savedRefs);
                } finally {
                    lifecycle.shutdownApplication();
                    lifecycle.waitForShutdown();
                }
            }
        }
    }

    private static BootstrapConfiguration configuration(MinioS3TestServer s3, Path localRoot) throws Exception {
        BootstrapConfiguration configuration = RuntimeHttpTestSupport.httpOnlyConfiguration(localRoot,
                config -> config.getTransport().getSsh().setEnabled(true));
        configuration.getStorage().setLocation("s3://" + s3.bucketName() + "/bootstrap");
        configuration.getStorage().setEndpoint(s3.endpoint());
        configuration.getStorage().setAuth(Map.of("accessKeyId", s3.accessKeyId(),
                "secretAccessKey", "env:S3_BOOTSTRAP_SECRET"));
        configuration.getBootstrap().getConfiguration().setRef(CONFIGURATION_REF);
        configuration.getBootstrap().getConfiguration().setPath(CONFIGURATION_PATH);
        configuration.getBootstrap().getKeyMaterial().setRef(MATERIAL_REF);
        configuration.getBootstrap().getKeyMaterial().setPath(MATERIAL_PATH);
        configuration.getBootstrap().getKeyMaterial().setPassword("env:" + PASSWORD_ENV);
        return configuration;
    }
}
