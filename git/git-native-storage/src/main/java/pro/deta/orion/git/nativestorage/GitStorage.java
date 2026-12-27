package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.nio.file.Path;

/** Opens repositories without retaining them; ownership of successful results passes to the caller. */
public interface GitStorage extends AutoCloseable {
    static GitStorage file(Path rootDirectory, OrionEventManager events) {
        return new FileRepositorySource(rootDirectory, events);
    }

    static GitStorage inMemory(OrionEventManager events) {
        return new InMemoryRepositorySource(events);
    }

    static Result<NativeGitRepository> openLocal(Path directory, OrionEventManager events) {
        return FileRepositorySource.open(directory.toAbsolutePath().normalize(), null, events);
    }

    static Result<NativeGitRepository> createLocal(Path directory, OrionEventManager events) {
        return FileRepositorySource.create(directory.toAbsolutePath().normalize(), events);
    }

    OrionEventManager events();

    default Object repositoryKey(RepositoryName name) {
        record Key(GitStorage storage, RepositoryName name) {}
        return new Key(this, name);
    }

    boolean exists(RepositoryName name);

    Result<NativeGitRepository> open(RepositoryName name);

    Result<NativeGitRepository> create(RepositoryName name);

    @Override
    void close();
}
