package pro.deta.orion;

import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.io.ByteArrayOutputStream;

import pro.deta.orion.event.OrionEventManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.storage.LocalBlobStorage;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import org.junit.jupiter.api.AfterEach;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import java.util.Set;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyMaterialBootstrapTest {
    private static final String PASSWORD_ENV = "ORION_TEST_KEY_MATERIAL_PASSWORD";
    private final OrionEventManager events = new OrionEventManager();

    private final GitStorage storage = GitStorage.inMemory(events);
    private final GitRepositories repositories = new GitRepositories();
    private final GitRepositoryFactory factory = new GitRepositoryFactory(storage, Map.of());

    @org.junit.jupiter.api.BeforeEach
    void startEvents() {
        events.onStart();
    }

    @AfterEach
    void closeRepositories() {
        try (factory; repositories) {
            // Release registered proxies before the factory closes their caches.
        } finally {
            events.onStop();
        }
    }

    @TempDir
    private Path tempDir;

    @Test
    void opensConfiguredRelativeStoreAndReloadsRetainedIdentity() throws Exception {
        BootstrapConfiguration configuration = configuration();
        byte[] payload = "jwt-input".getBytes(StandardCharsets.UTF_8);
        byte[] signature;
        KeyMaterialId active = new KeyMaterialId(signingAlias(configuration), 1);
        try (OrionKeyMaterial material = openMaterial(configuration,
                Map.of(PASSWORD_ENV, "test-password"),
                true)) {
            signature = material.sign(active, payload);
            assertThat(active.alias()).isEqualTo("cluster-signing-v2");
            VcRevision localRevision = new LocalBlobStorage(tempDir.resolve("security/orion.p12"), events)
                    .read(new VcRevision.Latest(), operation -> operation.revision());
            assertThat(new VcRevision.Stored(material.revision())).isEqualTo(localRevision);
        }

        try (OrionKeyMaterial material = openMaterial(configuration,
                Map.of(PASSWORD_ENV, "test-password"),
                false)) {
            assertThat(material.verify(active, payload, signature)).isTrue();
        }

        assertThat(Files.isRegularFile(tempDir.resolve("security/orion.p12"))).isTrue();
    }

    @Test
    void resolvesRelativeStoreBelowEnvironmentBaseDirectory() throws Exception {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().setBaseDir("env:ORION_TEST_ROOT/material-home");

        try (OrionKeyMaterial ignored = openMaterial(configuration,
                Map.of(
                        "ORION_TEST_ROOT", tempDir.toString(),
                        PASSWORD_ENV, "test-password"),
                true)) {
            // Opening the identity initializes the configured store.
        }

        assertThat(Files.isRegularFile(tempDir.resolve("material-home/security/orion.p12"))).isTrue();
    }

    @Test
    void reopensTheLatestVersionOfTheConfiguredSigningAlias() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Map<String, String> environment = Map.of(PASSWORD_ENV, "test-password");
        KeyMaterialId first = new KeyMaterialId(signingAlias(configuration), 1);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        try (OrionKeyMaterial material = openMaterial(configuration, environment, true);
             KeyMaterialOperation change = material.open(new VcRevision.Latest())) {
            change.material(first).keyPair(generator.generateKeyPair());
            change.delete(first);
            change.commit(VcChangeDescription.EMPTY);
        }
        try (OrionKeyMaterial material = openMaterial(configuration, environment, false)) {
            assertThat(material.resolve(new KeyMaterialId(signingAlias(configuration), 0)))
                    .isEqualTo(new KeyMaterialId("cluster-signing-v2", 2));
        }
    }

    @Test
    void missingProtectedPasswordFailsWithoutCreatingStore() {
        BootstrapConfiguration configuration = configuration();

        assertThatThrownBy(() -> openMaterial(configuration,
                Map.of(),
                false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(PASSWORD_ENV);
        assertThat(Files.exists(tempDir.resolve("security/orion.p12"))).isFalse();
    }

    @Test
    void createsAndReopensIdentityInConfiguredGitFile() throws Exception {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getKeyMaterial().setLocation("local:material");
        configuration.getBootstrap().getKeyMaterial().setPath("security/material.p12");
        Map<String, String> environment = Map.of(PASSWORD_ENV, "test-password");
        KeyMaterialId active = new KeyMaterialId(signingAlias(configuration), 1);
        byte[] publicKey;

        try (GitRepositories initial = new GitRepositories();
             OrionKeyMaterial material = KeyMaterialBootstrap.open(
                     configuration, signingAlias(configuration), environment, factory, initial, true, events)) {
            publicKey = material.read(active).publicKey().getEncoded();
        }

        try (OrionKeyMaterial material = openMaterial(configuration, environment, false)) {
            assertThat(material.read(active).publicKey().getEncoded())
                    .isEqualTo(publicKey);
        }
        assertThat(Files.exists(tempDir.resolve("security/orion.p12"))).isFalse();
    }

    @Test
    void requiresExplicitCreationAndDoesNotPopulateAnExistingEmptyStore() throws Exception {
        BootstrapConfiguration configuration = configuration();
        LocalBlobStorage store = new LocalBlobStorage(
                tempDir.resolve("security/orion.p12"), events);
        assertThatThrownBy(() -> openMaterial(
                configuration, Map.of(PASSWORD_ENV, "test-password"), false))
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("creation was not requested");
        assertThat(Files.exists(tempDir.resolve("security/orion.p12"))).isFalse();

        KeyStore emptyStore = KeyStore.getInstance("PKCS12");
        char[] password = "test-password".toCharArray();
        emptyStore.load(null, password);
        try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            emptyStore.store(output, password);
            Files.createDirectories(tempDir.resolve("security"));
            Files.write(tempDir.resolve("security/orion.p12"), output.toByteArray());
            Files.setPosixFilePermissions(
                    tempDir.resolve("security/orion.p12"),
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
        byte[] before = store.readBytes(new VcRevision.Latest());
        assertThatThrownBy(() -> openMaterial(
                configuration, Map.of(PASSWORD_ENV, "test-password"), true))
                .rootCause().isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("cluster-signing-v2");
        assertThat(store.readBytes(new VcRevision.Latest())).isEqualTo(before);
    }

    @Test
    void doesNotAddTheConfiguredSigningKeyToAnExistingStore() throws Exception {
        BootstrapConfiguration configuration = configuration();
        LocalBlobStorage store = new LocalBlobStorage(
                tempDir.resolve("security/orion.p12"), events);
        Files.createDirectories(tempDir.resolve("security"));
        Files.write(
                tempDir.resolve("security/orion.p12"),
                pro.deta.orion.test.util.OrionTestRuntime.pkcs12Content(
                        "test-password".toCharArray()));
        Files.setPosixFilePermissions(
                tempDir.resolve("security/orion.p12"),
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("test-password".toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     store,
                     new KeyMaterialCodec(options),
                     events))) {
            try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                modification.material("other-signing", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA)
                        .generate(2048);
                modification.commit(VcChangeDescription.EMPTY);
            }
        }
        byte[] before = store.readBytes(new VcRevision.Latest());
        assertThatThrownBy(() -> openMaterial(
                configuration, Map.of(PASSWORD_ENV, "test-password"), true))
                .rootCause().isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("cluster-signing-v2");
        assertThat(store.readBytes(new VcRevision.Latest())).isEqualTo(before);
    }

    @Test
    void rejectsBlankSigningAliasBeforeCreatingTheStore() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getKeyMaterial().getServerSigning().setAlias("  ");
        assertThatThrownBy(() -> openMaterial(
                configuration, Map.of(PASSWORD_ENV, "test-password"), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("signing alias");
        assertThat(Files.exists(tempDir.resolve("security/orion.p12"))).isFalse();
    }

    @Test
    void rejectsNonRsaSigningConfigurationBeforeCreatingTheStore() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getKeyMaterial().getServerSigning().setAlgorithm("ED25519");
        assertThatThrownBy(() -> openMaterial(
                configuration, Map.of(PASSWORD_ENV, "test-password"), true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("RSA");
        assertThat(Files.exists(tempDir.resolve("security/orion.p12"))).isFalse();
    }

    private OrionKeyMaterial openMaterial(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            boolean createIfMissing) throws Exception {
        return KeyMaterialBootstrap.open(configuration, signingAlias(configuration), environment,
                factory, repositories, createIfMissing, events);
    }

    private static String signingAlias(BootstrapConfiguration configuration) {
        return KeyMaterialBootstrap.signingAlias(configuration.getBootstrap().getKeyMaterial());
    }

    private BootstrapConfiguration configuration() {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getBootstrap().setBaseDir(tempDir.toString());
        configuration.getBootstrap().getKeyMaterial().setLocation("security/orion.p12");
        configuration.getBootstrap().getKeyMaterial().setPassword("env:" + PASSWORD_ENV);
        configuration.getBootstrap()
                .getKeyMaterial()
                .getServerSigning()
                .setAlias("cluster-signing-v2");
        return configuration;
    }
}
