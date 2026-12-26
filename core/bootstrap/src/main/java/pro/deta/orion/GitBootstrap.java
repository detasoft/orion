package pro.deta.orion;

import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitRepositorySource;
import pro.deta.orion.git.proxy.GitRepositoryRouter;
import pro.deta.orion.git.s3.GitStorageRoutes;
import pro.deta.orion.git.s3.S3RepositorySource;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.util.ConfigurationContext;
import pro.deta.orion.util.ResourceLocation;

import java.util.Map;

public record GitBootstrap(GitRepositoryRouter router, GitStorageRoutes storage) {
    static GitBootstrap open(BootstrapConfiguration configuration, Map<String, String> environment,
            OrionEventManager events) {
        S3Transport transport = new S3Transport();
        GitRepositorySource source;
        try {
            String location = configuration.getStorage().getLocation();
            if (ResourceLocation.parse(location, "Storage location").scheme().value().equals("s3")) {
                source = S3RepositorySource.shared(location, configuration.getStorage().getEndpoint(),
                        configuration.getStorage().getAuth(), environment, transport, events);
            } else {
                ConfigurationContext context = new ConfigurationContext(configuration, environment);
                source = GitRepositorySource.file(context.getFileGitStoragePath(), events);
            }
        } catch (RuntimeException failure) {
            try (transport) {
                throw failure;
            }
        }
        return assemble(source, transport, environment, events);
    }

    @TestOnly
    public static GitBootstrap open(GitRepositorySource source, Map<String, String> environment,
            OrionEventManager events) {
        return assemble(source, new S3Transport(), environment, events);
    }

    private static GitBootstrap assemble(GitRepositorySource source, S3Transport transport,
            Map<String, String> environment, OrionEventManager events) {
        GitStorageRoutes storage = new GitStorageRoutes(source, transport, events);
        try {
            return new GitBootstrap(GitRepositoryRouter.bootstrap(storage, environment), storage);
        } catch (RuntimeException failure) {
            try (storage) {
                throw failure;
            }
        }
    }
}
