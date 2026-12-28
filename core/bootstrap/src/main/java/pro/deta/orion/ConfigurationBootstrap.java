package pro.deta.orion;

import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.bootstrap.config.BootstrapConfigurationSourceConfig;
import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.git.fileapi.GitBlobStorage;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;

import java.util.Optional;

/** Prepares the configuration source during bootstrap and opens its storage for runtime. */
public final class ConfigurationBootstrap {
    private ConfigurationBootstrap() {
    }

    public static BlobOrionConfigurationStorage open(BootstrapConfiguration configuration,
            GitRepositoryFactory factory, GitRepositories repositories, boolean createIfMissing) {
        BootstrapConfigurationSourceConfig source = configuration.getBootstrap().getConfiguration();
        Optional<GitFile> gitFile = createIfMissing
                ? factory.initializeBootstrap(BootstrapSource.CONFIGURATION, source, repositories)
                : factory.openBootstrap(BootstrapSource.CONFIGURATION, source, repositories);
        return storage(gitFile.orElseThrow(
                () -> new IllegalArgumentException("Configuration requires a Git repository")));
    }

    public static BlobOrionConfigurationStorage storage(GitFile file) {
        return new BlobOrionConfigurationStorage(new GitBlobStorage(file), file.events());
    }
}
