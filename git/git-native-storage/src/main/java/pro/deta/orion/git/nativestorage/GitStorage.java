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

    boolean exists(RepositoryName name);

    Result<NativeGitRepository> open(RepositoryName name);

    Result<NativeGitRepository> create(RepositoryName name);

    default NativeGitRepository openOrCreate(String repositoryName) {
        RepositoryName name = RepositoryName.parse(repositoryName);
        Result<NativeGitRepository> result = open(name);
        if (result instanceof Result.Failure<NativeGitRepository> missing
                && missing.code() == Result.FailureCode.NOT_FOUND) {
            result = create(name);
            if (result instanceof Result.Failure<NativeGitRepository> raced
                    && raced.code() == Result.FailureCode.FILE_ALREADY_EXISTS) {
                result = open(name);
            }
        }
        return result.valueOrFailure("Cannot open Git repository");
    }

    @Override
    void close();
}
