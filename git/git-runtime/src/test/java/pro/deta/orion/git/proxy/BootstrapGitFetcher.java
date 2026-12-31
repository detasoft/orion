package pro.deta.orion.git.proxy;

import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.nativestorage.NativeGitRepository;

@FunctionalInterface
interface BootstrapGitFetcher {
    void fetch(
            GitUrl location,
            GitRepository peer,
            NativeGitRepository repository) throws java.io.IOException;
}
