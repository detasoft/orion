package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.nativestorage.NativeGitRepository;

@FunctionalInterface
interface BootstrapGitFetcher {
    void fetch(
            GitUrl location,
            GitClientTransport transport,
            NativeGitRepository repository) throws java.io.IOException;
}
