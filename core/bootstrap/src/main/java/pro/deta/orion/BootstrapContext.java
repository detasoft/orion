package pro.deta.orion;

import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.config.OrionVersionedConfigurationStorage;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.s3.S3RepositorySource;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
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

    private final S3Transport transport;
    private final GitStorage storage;
    private final GitRepositories repositories;
    private final GitRepositoryFactory factory;
    private final OrionKeyMaterial keyMaterial;
    private final BlobOrionConfigurationStorage configurationStorage;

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
        return new BootstrapContext(configuration, environment, creation, events, null);
    }

    BootstrapContext(BootstrapConfiguration configuration, Map<String, String> environment,
            KeyMaterialCreation creation, OrionEventManager events, GitStorage supplied) {
        transport = new S3Transport();
        try {
            storage = supplied == null ? defaultStorage(configuration, environment, events, transport) : supplied;
        } catch (RuntimeException failure) {
            try (transport) {
                throw failure;
            }
        }
        repositories = GitRepositories.empty(storage);
        BlobOrionConfigurationStorage xml = null;
        try {
            factory = new GitRepositoryFactory(repositories, environment);
            xml = ConfigurationBootstrap.open(configuration, environment, factory, repositories, events);
            keyMaterial = KeyMaterialBootstrap.open(configuration, environment, factory, repositories,
                    creation, events);
            configurationStorage = xml;
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            try (transport; repositories; BlobOrionConfigurationStorage opened = xml) {
                throw new IllegalStateException(FAILURE_MESSAGE, failure);
            }
        }
    }

    static GitStorage defaultStorage(BootstrapConfiguration configuration, Map<String, String> environment,
            OrionEventManager events, S3Transport transport) {
        String location = configuration.getStorage().getLocation();
        if (ResourceLocation.parse(location, "Storage location").scheme().value().equals("s3")) {
            return S3RepositorySource.shared(location, configuration.getStorage().getEndpoint(),
                    configuration.getStorage().getAuth(), environment, transport, events);
        }
        ConfigurationContext context = new ConfigurationContext(configuration, environment);
        return GitStorage.file(context.getFileGitStoragePath(), events);
    }

    public GitStorage defaultStorage() {
        return storage;
    }

    public S3Transport s3Transport() {
        return transport;
    }

    public GitRepositoryFactory gitRepositoryFactory() {
        return factory;
    }

    public GitRepositories repositoryProvider() {
        return repositories;
    }

    public OrionVersionedConfigurationStorage configurationStorage() {
        return configurationStorage;
    }

    public OrionKeyMaterial keyMaterial() {
        return keyMaterial;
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
        try (transport; repositories; keyMaterial; configurationStorage) {
            // Close subscriptions before repositories and their shared transport.
        }
    }
}
