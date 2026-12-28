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

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

/** Prepares the configuration source during bootstrap and opens its storage for runtime. */
public final class ConfigurationBootstrap {
    private ConfigurationBootstrap() {
    }

    public static BlobOrionConfigurationStorage open(BootstrapConfiguration configuration,
            Map<String, String> environment, GitRepositoryFactory factory,
            GitRepositories repositories, OrionEventManager events) {
        BootstrapConfigurationSourceConfig source = configuration.getBootstrap().getConfiguration();
        Optional<GitFile> gitFile = source.isCreateDefaultIfMissing()
                ? factory.initializeBootstrap(GitRepositoryFactory.CONFIGURATION_SOURCE, source, repositories)
                : factory.openBootstrap(GitRepositoryFactory.CONFIGURATION_SOURCE, source, repositories);
        if (gitFile.isPresent()) return storage(gitFile.orElseThrow());

        ResourceLocation location = ResourceLocation.parse(source.getLocation(), "Configuration file");
        if (!"localfile".equals(location.scheme().value())) {
            throw new IllegalArgumentException("Configuration requires a Git repository");
        }
        if (location.uri().getRawAuthority() != null || location.uri().getRawQuery() != null
                || location.uri().getRawFragment() != null) {
            throw new IllegalArgumentException("Configuration file requires a local path");
        }
        String path = location.pathOrSchemeSpecificPart("Configuration file path is required");
        Path file = ConfigurationContext.baseDirectory(configuration, environment).resolve(path).normalize();
        if (!source.isCreateDefaultIfMissing() && !java.nio.file.Files.isRegularFile(file)) {
            throw new IllegalArgumentException("Configuration file is missing");
        }
        return new BlobOrionConfigurationStorage(new LocalBlobStorage(file, events), events);
    }

    public static BlobOrionConfigurationStorage storage(GitFile file) {
        return new BlobOrionConfigurationStorage(new GitBlobStorage(file), file.events());
    }
}
