package pro.deta.orion;

import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.bootstrap.config.BootstrapConfigurationSourceConfig;
import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.git.fileapi.GitBlobStorage;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.storage.LocalBlobStorage;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;

import java.nio.file.Path;
import java.util.Map;

/** Prepares the configuration source during bootstrap and opens its storage for runtime. */
public final class ConfigurationBootstrap {
    private ConfigurationBootstrap() {
    }

    public static BlobOrionConfigurationStorage open(BootstrapConfiguration configuration,
            Map<String, String> environment, GitRepositoryFactory factory,
            GitRepositories repositories,
            OrionEventManager events) {
        BootstrapConfigurationSourceConfig source = repositoryConfiguration(configuration, environment);
        if (source.getLocation().startsWith("localfile:")) {
            String path = source.getLocation().substring("localfile:".length());
            if (path.isBlank()) throw new IllegalArgumentException("Configuration file path is required");
            Path file = ConfigurationContext.baseDirectory(configuration, environment).resolve(path).normalize();
            if (!source.isCreateDefaultIfMissing() && !java.nio.file.Files.isRegularFile(file)) {
                throw new IllegalArgumentException("Configuration file is missing");
            }
            return new BlobOrionConfigurationStorage(new LocalBlobStorage(file, events), events);
        }
        GitFile file = (source.isCreateDefaultIfMissing()
                ? factory.initializeBootstrap(GitRepositoryFactory.CONFIGURATION_SOURCE, source, repositories)
                : factory.openBootstrap(GitRepositoryFactory.CONFIGURATION_SOURCE, source, repositories))
                .orElseThrow(() -> new IllegalArgumentException("Configuration requires a Git repository"));
        return storage(file);
    }

    public static BlobOrionConfigurationStorage storage(GitFile file) {
        return new BlobOrionConfigurationStorage(new GitBlobStorage(file), file.events());
    }

    private static BootstrapConfigurationSourceConfig repositoryConfiguration(
            BootstrapConfiguration configuration, Map<String, String> environment) {
        BootstrapConfigurationSourceConfig configured = configuration.getBootstrap().getConfiguration();
        ResourceLocation location = ResourceLocation.parse(configured.getLocation(), "Configuration repository");
        if (!(location.scheme() instanceof ResourceScheme.File)
                && !(location.scheme() instanceof ResourceScheme.Empty)) {
            return configured;
        }
        if (location.uri().getRawAuthority() != null || location.uri().getRawQuery() != null
                || location.uri().getRawFragment() != null) {
            throw new IllegalArgumentException("Configuration file location must contain only a local repository path");
        }
        Path root = Path.of(location.scheme() instanceof ResourceScheme.Empty
                ? location.raw() : location.pathOrSchemeSpecificPart("Configuration repository must include a path"));
        Path directory = ConfigurationContext.baseDirectory(configuration, environment).resolve(root).normalize();
        BootstrapConfigurationSourceConfig source = new BootstrapConfigurationSourceConfig();
        source.setLocation(directory.toUri().toString());
        source.setRef(configured.selectedRef());
        source.setPath(configured.getPath());
        source.setAuth(configured.getAuth());
        source.setCreateDefaultIfMissing(configured.isCreateDefaultIfMissing());
        return source;
    }
}
