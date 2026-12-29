package pro.deta.orion.storage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcModificationException;
import pro.deta.orion.util.VcResource;
import pro.deta.orion.util.VcRevision;

import java.io.FileNotFoundException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Objects;

/**
 * One owner applies the content of this storage. The storage keeps the revision the owner last accepted
 * readable until the owner accepts another one, even when the backend can no longer open it.
 */
public abstract class BlobStorage extends VcResource<BlobStorage.BlobStorageOperations> {
    private VcRevision applied;
    /** The accepted content; null when the accepted revision has no blob. */
    private byte[] appliedContent;

    protected BlobStorage(OrionEventManager eventManager) {
        super(eventManager);
    }

    /** The revision the owner last accepted. */
    public final synchronized VcRevision applied() {
        if (applied == null) throw new IllegalStateException("No revision has been applied");
        return applied;
    }

    /** Whether the accepted revision has a blob. */
    public final synchronized boolean hasAppliedContent() {
        applied();
        return appliedContent != null;
    }

    private synchronized void accept(VcRevision revision, BlobStorageOperations content) {
        byte[] bytes;
        try {
            bytes = content.readContent();
        } catch (UncheckedIOException absent) {
            if (!(absent.getCause() instanceof FileNotFoundException)) throw absent;
            bytes = null;
        }
        if (appliedContent != null) Arrays.fill(appliedContent, (byte) 0);
        appliedContent = bytes;
        applied = revision;
    }

    /** Opens a revision of the backend; an unavailable revision fails with an unchecked exception. */
    protected abstract BlobStorageOperations openRevision(VcRevision.ReadTarget target);

    @Override
    protected final BlobStorageOperations createOperation(VcRevision.ReadTarget target) {
        try {
            return openRevision(target);
        } catch (IllegalArgumentException | UncheckedIOException unavailable) {
            BlobStorageOperations retained = openApplied(target);
            if (retained == null) throw unavailable;
            return retained;
        }
    }

    /** The accepted content after the backend has replaced it; it can be read but not committed. */
    private synchronized BlobStorageOperations openApplied(VcRevision.ReadTarget target) {
        if (appliedContent == null || !target.equals(applied)) return null;
        byte[] retained = Arrays.copyOf(appliedContent, appliedContent.length);
        return new BlobStorageOperations(applied) {
            private byte[] content = retained;

            @Override
            public byte[] readContent() {
                return Arrays.copyOf(content, content.length);
            }

            @Override
            public void write(byte[] bytes) {
                Arrays.fill(content, (byte) 0);
                content = Arrays.copyOf(bytes, bytes.length);
            }

            @Override
            protected VcRevision.Stored commitChanges(VcChangeDescription description) {
                VcRevision actual;
                try (BlobStorageOperations latest = openRevision(new VcRevision.Latest())) {
                    actual = latest.revision();
                }
                throw new VcModificationException(revision(), actual);
            }

            @Override
            public void close() {
                Arrays.fill(content, (byte) 0);
            }
        };
    }

    public final byte[] readBytes(VcRevision.ReadTarget revision) {
        return read(revision, BlobStorageOperations::readContent);
    }

    public boolean isCurrent(VcRevision revision) {
        return read(new VcRevision.Latest(), operation -> operation.revision().equals(revision));
    }

    public abstract class BlobStorageOperations extends VcOperation {
        protected BlobStorageOperations(VcRevision revision) {
            super(revision);
        }

        public abstract byte[] readContent();

        public abstract void write(byte[] bytes);

        /**
         * The owner applied the content of this operation as the given revision: the opened revision,
         * or the revision its commit returned.
         */
        public final void accept(VcRevision revision) {
            BlobStorage.this.accept(Objects.requireNonNull(revision, "revision"), this);
        }
    }
}
