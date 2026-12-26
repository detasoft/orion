package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.nio.file.Path;
import java.util.List;

/** Opens repositories without retaining them; ownership of successful results passes to the caller. */
public interface GitRepositorySource extends AutoCloseable {
    static GitRepositorySource file(Path rootDirectory, OrionEventManager events) {
        return new FileRepositorySource(rootDirectory, events);
    }

    static GitRepositorySource inMemory(OrionEventManager events) {
        return new InMemoryRepositorySource(events);
    }

    List<String> repositoryNames();

    boolean exists(RepositoryName name);

    Result<NativeGitRepository> open(RepositoryName name);

    Result<NativeGitRepository> create(RepositoryName name);

    default GitRepositorySource sourceFor(RepositoryName name) {
        return this;
    }

    default GitRepositorySource defaultSource() {
        return this;
    }

    default Result<NativeGitRepository> reuse(RepositoryName name, NativeGitRepository repository) {
        return new Result.Success<>(repository);
    }

    default boolean visible(RepositoryName name) {
        return true;
    }

    default boolean retainedAvailable(RepositoryName name) {
        return true;
    }

    default boolean isPublicRepositoryName(String name) {
        return true;
    }

    @Override
    void close();
}
