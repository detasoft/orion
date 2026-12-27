package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;

import java.util.Optional;

final class ProxyFixture {
    final GitRepositories repositories;
    final GitRepositoryFactory factory;
    final GitProxyConfiguration proxies;

    ProxyFixture(GitStorage storage, BootstrapSecretResolver resolver,
            BootstrapGitFetcher fetcher, BootstrapGitPusher pusher) {
        repositories = new GitRepositories(storage);
        factory = new GitRepositoryFactory(repositories, resolver, fetcher, pusher);
        proxies = new GitProxyConfiguration(factory, repositories);
    }

    Optional<GitFile> resolveBootstrap(String id, BootstrapSourceConfig source, boolean allowMissing) {
        return factory.resolveBootstrap(id, source, allowMissing, repositories::register);
    }
}
