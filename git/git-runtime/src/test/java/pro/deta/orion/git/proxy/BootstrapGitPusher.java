package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.GitRepository;

import java.util.List;

@FunctionalInterface
interface BootstrapGitPusher {
    List<Boolean> push(
            GitUrl location,
            GitClientTransport transport,
            NativeGitRepository repository,
            GitRepository.PackSource received,
            List<RefUpdate> updates,
            boolean atomic) throws java.io.IOException;
}
