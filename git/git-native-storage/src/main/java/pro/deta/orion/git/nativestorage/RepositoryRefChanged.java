package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.type.OrionEvent;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.util.Objects;
import java.util.Optional;

/** A completed ref change. Branch consumers can interpret the object IDs as commit IDs. */
public final class RepositoryRefChanged extends OrionEvent {
    public enum Type { CREATED, UPDATED, DELETED }

    private final RepositoryId repositoryId;
    private final RefUpdate update;

    public RepositoryRefChanged(RepositoryId repositoryId, RefUpdate update) {
        this.repositoryId = Objects.requireNonNull(repositoryId, "repositoryId");
        this.update = Objects.requireNonNull(update, "update");
    }

    public RepositoryId repositoryId() {
        return repositoryId;
    }

    public RefId ref() {
        return update.ref();
    }

    public Type type() {
        if (update.newId().isEmpty()) return Type.DELETED;
        return update.expectedOld().isEmpty() ? Type.CREATED : Type.UPDATED;
    }

    public Optional<CommitId> previousCommit() {
        return update.expectedOld().map(RepositoryRefChanged::asCommit);
    }

    public CommitId commit() {
        return asCommit(update.newId().orElseThrow(() -> new IllegalStateException("Ref was deleted")));
    }

    private static CommitId asCommit(ObjectId id) {
        return id instanceof CommitId commit ? commit : new CommitId(id.toBytes());
    }
}
