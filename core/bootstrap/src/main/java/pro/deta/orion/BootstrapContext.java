package pro.deta.orion;

import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.config.OrionVersionedConfigurationStorage;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend;
import pro.deta.orion.git.s3.S3NativeGitRepositoryFactory;
import pro.deta.orion.git.s3.ConfiguredNativeGitRepositoryFactory;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.SigningMaterialSet;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.bootstrap.config.KeyMaterialConfig;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.ResourceLocation;
import java.io.IOException;
import java.security.GeneralSecurityException;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeyMaterialConstants;
import java.util.Set;
import java.util.Map;
import java.util.List;
import java.util.Objects;

public final class BootstrapContext implements AutoCloseable {
    private static final String FAILURE_MESSAGE = "Bootstrap inputs are unavailable or invalid";

    private final NativeGitRepositoryFactory repositoryFactory;
    private final OrionKeyMaterial keyMaterial;
    private final SigningMaterialSet signingMaterial;
    private final BlobOrionConfigurationStorage configurationStorage;

    private BootstrapContext(
            NativeGitRepositoryFactory repositoryFactory,
            OrionKeyMaterial keyMaterial,
            SigningMaterialSet signingMaterial,
            BlobOrionConfigurationStorage configurationStorage) {
        this.repositoryFactory = repositoryFactory;
        this.keyMaterial = keyMaterial;
        this.signingMaterial = signingMaterial;
        this.configurationStorage = configurationStorage;
    }

    public static BootstrapContext open(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            OrionEventManager events) {
        return open(configuration, environment, new KeyMaterialCreation(false), events);
    }

    public static BootstrapContext open(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            KeyMaterialCreation creation,
            OrionEventManager events) {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(environment, "environment");
        return open(configuration, environment, null, creation, events);
    }

    static NativeGitRepositoryBackend createRepositoryBackend(
            BootstrapConfiguration configuration, Map<String, String> environment, S3Transport transport,
            OrionEventManager events) {
        String location = configuration.getStorage().getLocation();
        if (ResourceLocation.parse(location, "Storage location").scheme().value().equals("s3")) {
            return S3NativeGitRepositoryFactory.shared(location, configuration.getStorage().getEndpoint(),
                    configuration.getStorage().getAuth(), environment, transport, events);
        }
        ConfigurationContext context = new ConfigurationContext(configuration, environment);
        return NativeGitRepositoryBackend.file(context.getFileGitStoragePath(), events);
    }

    @TestOnly
    static BootstrapContext open(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            NativeGitRepositoryBackend backend,
            OrionEventManager events) {
        return open(configuration, environment, backend, new KeyMaterialCreation(false), events);
    }

    static BootstrapContext open(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            NativeGitRepositoryBackend backend,
            KeyMaterialCreation creation,
            OrionEventManager events) {
        Objects.requireNonNull(events, "events");
        OrionKeyMaterial keyMaterial = null;
        S3Transport s3Transport = new S3Transport();
        NativeGitRepositoryFactory provider = null;
        NativeGitRepositoryBackend selectedBackend = backend;
        try {
            if (selectedBackend == null) {
                selectedBackend = createRepositoryBackend(configuration, environment, s3Transport, events);
            }
            ConfiguredNativeGitRepositoryFactory storageFactory =
                    new ConfiguredNativeGitRepositoryFactory(selectedBackend, s3Transport, events);
            provider = NativeGitRepositoryFactory.bootstrap(storageFactory, environment);
            GitFile file = ConfigurationBootstrap.prepare(configuration, environment, provider);

            KeyMaterialConfig configuredMaterial = configuration.getBootstrap().getKeyMaterial();
            keyMaterial = KeyMaterialBootstrap.open(configuration, environment, provider, creation, events);
            return new BootstrapContext(provider, keyMaterial,
                    KeyMaterialBootstrap.signingMaterial(configuredMaterial), ConfigurationBootstrap.storage(file));
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            try {
                if (provider == null) s3Transport.close();
                else closeResources(provider.provider(), keyMaterial, null);
            } catch (RuntimeException cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
            }
            if (selectedBackend == null && failure instanceof RuntimeException invalidStorage) {
                throw invalidStorage;
            }
            throw new IllegalStateException(FAILURE_MESSAGE, failure);
        }
    }

    public S3Transport s3Transport() {
        return storageFactory().transport();
    }

    public ConfiguredNativeGitRepositoryFactory storageFactory() {
        return (ConfiguredNativeGitRepositoryFactory) repositoryFactory.backend();
    }

    public NativeGitRepositoryProvider repositoryProvider() {
        return repositoryFactory.provider();
    }

    public NativeGitRepositoryFactory repositoryFactory() {
        return repositoryFactory;
    }

    public OrionVersionedConfigurationStorage configurationStorage() {
        return configurationStorage;
    }

    public OrionKeyMaterial keyMaterial() {
        return keyMaterial;
    }

    public SigningMaterialSet signingMaterial() {
        return signingMaterial;
    }

    public synchronized KeyPairProvider sshHostKeys(List<String> references)
            throws IOException, GeneralSecurityException {
        if (references == null) {
            throw new IllegalArgumentException("SSH host key references must not be null");
        }
        for (String reference : references) {
            if (reference == null || reference.isBlank()) {
                throw new IllegalArgumentException("SSH host key alias must not be empty");
            }
        }
        List<String> selected = List.copyOf(references);
        if (selected.isEmpty()
                && keyMaterial.sshHostKeyPairs(List.of()).isEmpty()) {
            try (KeyMaterialOperation modification = keyMaterial.open(
                    new VcRevision.Stored(keyMaterial.revision()))) {
                modification.generateKey("ssh-host-rsa-v1", Set.of(KeyMaterialPurpose.SSH_HOST),
                        KeyMaterialAlgorithm.RSA, KeyMaterialConstants.RSA_KEY_SIZE_BITS);
                modification.generateKey("ssh-host-ec-v1", Set.of(KeyMaterialPurpose.SSH_HOST),
                        KeyMaterialAlgorithm.EC, KeyMaterialConstants.EC_KEY_SIZE_BITS);
                modification.commit(VcChangeDescription.EMPTY);
            }
        }
        keyMaterial.sshHostKeyPairs(selected);
        return session -> keyMaterial.sshHostKeyPairs(selected);
    }

    @Override
    public void close() {
        closeResources(repositoryFactory.provider(), keyMaterial, configurationStorage);
    }

    private static void closeResources(NativeGitRepositoryProvider provider, OrionKeyMaterial material,
            BlobOrionConfigurationStorage storage) {
        try (provider; material) {
            if (storage != null) storage.close();
        }
    }
}
