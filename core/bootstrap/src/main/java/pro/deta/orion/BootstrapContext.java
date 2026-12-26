package pro.deta.orion;

import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.config.OrionVersionedConfigurationStorage;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.SigningMaterialSet;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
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

    private final GitBootstrap git;
    private final OrionKeyMaterial keyMaterial;
    private final SigningMaterialSet signingMaterial;
    private final BlobOrionConfigurationStorage configurationStorage;

    private BootstrapContext(
            GitBootstrap git,
            OrionKeyMaterial keyMaterial,
            SigningMaterialSet signingMaterial,
            BlobOrionConfigurationStorage configurationStorage) {
        this.git = git;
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
        Objects.requireNonNull(events, "events");
        return open(configuration, environment, GitBootstrap.open(configuration, environment, events),
                creation, events);
    }

    static BootstrapContext open(BootstrapConfiguration configuration, Map<String, String> environment,
            GitBootstrap git, KeyMaterialCreation creation, OrionEventManager events) {
        OrionKeyMaterial keyMaterial = null;
        try {
            GitFile file = ConfigurationBootstrap.prepare(configuration, environment, git.router());
            SigningMaterialSet signing = KeyMaterialBootstrap.signingMaterial(
                    configuration.getBootstrap().getKeyMaterial());
            keyMaterial = KeyMaterialBootstrap.open(configuration, environment, git.router(), signing,
                    creation, events);
            return new BootstrapContext(git, keyMaterial, signing, ConfigurationBootstrap.storage(file));
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            try {
                closeResources(git.router().provider(), keyMaterial, null);
            } catch (RuntimeException cleanup) {
                if (failure != cleanup) failure.addSuppressed(cleanup);
            }
            throw new IllegalStateException(FAILURE_MESSAGE, failure);
        }
    }

    public GitBootstrap git() {
        return git;
    }

    public NativeGitRepositoryProvider repositoryProvider() {
        return git.router().provider();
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
        closeResources(repositoryProvider(), keyMaterial, configurationStorage);
    }

    private static void closeResources(NativeGitRepositoryProvider provider, OrionKeyMaterial material,
            BlobOrionConfigurationStorage storage) {
        try (provider; material) {
            if (storage != null) storage.close();
        }
    }
}
