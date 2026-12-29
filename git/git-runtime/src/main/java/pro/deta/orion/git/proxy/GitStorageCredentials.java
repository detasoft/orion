package pro.deta.orion.git.proxy;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitStorage;

/** Opens factory-owned storage at a URL stripped of its repository name fragment. */
@FunctionalInterface
public interface GitStorageCredentials {
    GitStorage storage(String location, OrionEventManager events);
}
