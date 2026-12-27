package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.util.Objects;

/** Creates ephemeral repositories; their owner keeps the only registry. */
final class InMemoryRepositorySource implements GitStorage {
    private final OrionEventManager events;

    InMemoryRepositorySource(OrionEventManager events) {
        this.events = Objects.requireNonNull(events, "events");
    }

    @Override
    public OrionEventManager events() {
        return events;
    }

    @Override
    public boolean exists(RepositoryName name) {
        return false;
    }

    @Override
    public Result<NativeGitRepository> open(RepositoryName name) {
        return new Result.Failure<>(Result.FailureCode.NOT_FOUND,
                "In-memory repository does not exist: " + name.value());
    }

    @Override
    public Result<NativeGitRepository> create(RepositoryName name) {
        return new Result.Success<>(NativeGitRepository.createInMemory(name, events));
    }

    @Override
    public void close() {
    }
}
