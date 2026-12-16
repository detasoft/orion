package pro.deta.orion.util;

import pro.deta.orion.event.OrionEventManager;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Open one operation to read several fields from the same version. For a single result, concrete resources
 * expose shortcuts backed by read, which opens and closes the operation for the caller.
 */
public abstract class VcResource<O extends VcResource.VcOperation> {
    private final ReentrantReadWriteLock resourceLock = new ReentrantReadWriteLock();
    private final UUID id = UUID.randomUUID();
    protected final OrionEventManager events;

    protected VcResource(OrionEventManager eventManager) {
        events = Objects.requireNonNull(eventManager, "eventManager");
    }

    public final UUID id() {
        return id;
    }

    public final O open(VcRevision.ReadTarget revision) {
        Objects.requireNonNull(revision, "revision");
        if (canOpenSnapshotDuringCommit()) {
            return Objects.requireNonNull(createOperation(revision), "operation");
        }
        resourceLock.readLock().lock();
        try {
            return Objects.requireNonNull(createOperation(revision), "operation");
        } finally {
            resourceLock.readLock().unlock();
        }
    }

    /** Whether the backend can pin a consistent snapshot while a commit is in progress. */
    protected boolean canOpenSnapshotDuringCommit() {
        return false;
    }

    protected abstract O createOperation(VcRevision.ReadTarget revision);

    public final <T, E extends Exception> T read(VcRevision.ReadTarget revision,
            CheckedFunction<? super O, ? extends T, E> action) throws E {
        Objects.requireNonNull(action, "action");
        try (O operation = open(revision)) {
            return action.apply(operation);
        }
    }

    protected final void publishChange(VcRevision oldRevision, VcRevision revision) {
        Objects.requireNonNull(oldRevision, "oldRevision");
        Objects.requireNonNull(revision, "revision");
        if (!oldRevision.equals(revision)) {
            events.publish(id, new VcResourceModified(id, oldRevision, revision));
        }
    }

    public abstract class VcOperation implements AutoCloseable {
        private final VcRevision revision;

        protected VcOperation(VcRevision revision) {
            this.revision = Objects.requireNonNull(revision, "revision");
        }

        public final VcRevision revision() {
            return revision;
        }

        public final VcRevision.Stored commit(VcChangeDescription description) throws IOException {
            Objects.requireNonNull(description, "description");
            if (resourceLock.getReadHoldCount() > 0 && !resourceLock.isWriteLockedByCurrentThread()) {
                throw new IllegalStateException("Cannot commit while opening an operation");
            }
            VcRevision.Stored committed;
            resourceLock.writeLock().lock();
            try {
                committed = Objects.requireNonNull(commitChanges(description), "committed revision");
            } finally {
                resourceLock.writeLock().unlock();
            }
            afterCommit(committed);
            return committed;
        }

        protected abstract VcRevision.Stored commitChanges(VcChangeDescription description) throws IOException;

        /** Runs after releasing the write lock. Concurrent commits may publish out of order. */
        protected void afterCommit(VcRevision.Stored committed) throws IOException {}

        @Override
        public abstract void close();
    }
}
