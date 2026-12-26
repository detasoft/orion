package pro.deta.orion;

import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.bootstrap.config.BootstrapConfigurationSourceConfig;
import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.git.fileapi.GitBlobStorage;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileEvents;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;

import java.nio.file.Path;
import java.util.Map;

/** Prepares the configuration source during bootstrap and opens its storage for runtime. */
public final class ConfigurationBootstrap {
    private ConfigurationBootstrap() {
    }

    public static GitFile prepare(
            BootstrapConfiguration configuration,
            Map<String, String> environment,
            NativeGitRepositoryFactory repositories) {
        BootstrapConfigurationSourceConfig source = repositoryConfiguration(configuration, environment);
        return repositories.resolveBootstrap(
                        NativeGitRepositoryFactory.CONFIGURATION_SOURCE, source, source.isCreateDefaultIfMissing())
                .orElseThrow(() -> new IllegalArgumentException("Configuration requires a Git repository"));
    }

    public static BlobOrionConfigurationStorage storage(GitFile file) {
        GitFileEvents events = new GitFileEvents(file);
        return new BlobOrionConfigurationStorage(new GitBlobStorage(events), events.events());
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
