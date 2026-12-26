package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.util.Subscription;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcResourceModified;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.VcModificationException;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.Optional;

public final class GitBlobStorage extends BlobStorage implements AutoCloseable {
    private final GitFile file;
    private final Subscription subscription;

    public GitBlobStorage(GitFile file) {
        super(file.events());
        this.file = file;
        subscription = events.subscribe(RepositoryRefChanged.class, this::accept);
    }

    private static VcRevision revisionOf(Optional<? extends ObjectId> commit) {
        return commit.<VcRevision>map(id -> new VcRevision.Stored(id.toHex()))
                .orElseGet(VcRevision.Absent::new);
    }

    private VcRevision currentRevision() {
        return revisionOf(file.revision());
    }

    @Override
    public boolean isCurrent(VcRevision revision) {
        CommitId expected = revision instanceof VcRevision.Stored stored ? new CommitId(stored.value()) : null;
        try {
            return file.isCurrent(expected);
        } catch (GitOperationException failure) {
            throw new IllegalStateException("Cannot check Git blob revision", failure);
        }
    }

    private void accept(RepositoryRefChanged change) {
        try {
            if (!file.contentChanged(change)) return;
        } catch (GitOperationException | RuntimeException failure) {
            System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                    "Cannot inspect Git file change for " + file, failure);
            return;
        }
        change.publish(new VcResourceModified(id(), revisionOf(change.previousCommit()),
                new VcRevision.Stored(change.commit().toHex())));
    }

    @Override
    protected boolean canOpenSnapshotDuringCommit() {
        return true;
    }

    @Override
    protected BlobStorageOperations createOperation(VcRevision.ReadTarget target) {
        VcRevision base = switch (target) {
            case VcRevision.Latest ignored -> currentRevision();
            case VcRevision.Stored stored -> stored;
            case VcRevision.Absent absent -> absent;
        };
        if (base instanceof VcRevision.Absent absent) {
            VcRevision current = currentRevision();
            if (!absent.equals(current)) throw new VcModificationException(absent, current);
        }
        return new BlobStorageOperations(base) {
            private byte[] content;
            private State state = State.UNLOADED;

            private void requireOpen() {
                if (state == State.CLOSED) throw new IllegalStateException("Blob operation is closed");
            }

            /** Reads the opened revision once; a write makes the original content unnecessary. */
            private void load() {
                if (state != State.UNLOADED) return;
                content = readSnapshot(revision());
                state = State.LOADED;
            }

            @Override
            public byte[] readContent() {
                requireOpen();
                load();
                if (content == null) throw new UncheckedIOException(new FileNotFoundException("Git blob is absent"));
                return Arrays.copyOf(content, content.length);
            }

            @Override
            public void write(byte[] bytes) {
                requireOpen();
                byte[] copy = Arrays.copyOf(bytes, bytes.length);
                if (content != null) Arrays.fill(content, (byte) 0);
                content = copy;
                state = State.MODIFIED;
            }

            @Override
            protected VcRevision.Stored commitChanges(VcChangeDescription description) throws IOException {
                requireOpen();
                if (state != State.MODIFIED) {
                    load();
                    if (revision() instanceof VcRevision.Stored stored) return stored;
                    throw new IllegalStateException("No blob content prepared");
                }
                CommitId expected = revision() instanceof VcRevision.Stored stored ? new CommitId(stored.value()) : null;
                try {
                    return new VcRevision.Stored(file.write(expected, content, description).toHex());
                } catch (GitRefConflictException failure) {
                    VcRevision actual = revisionOf(failure.actual());
                    VcModificationException conflict = new VcModificationException(revision(), actual);
                    conflict.initCause(failure);
                    throw conflict;
                }
            }

            @Override
            public void close() {
                if (content != null) Arrays.fill(content, (byte) 0);
                content = null;
                state = State.CLOSED;
            }
        };
    }

    private enum State { UNLOADED, LOADED, MODIFIED, CLOSED }

    private byte[] readSnapshot(VcRevision revision) {
        if (!(revision instanceof VcRevision.Stored stored)) return null;
        try {
            return file.read(new CommitId(stored.value()));
        } catch (GitRepositoryFileNotFoundException missing) {
            return null;
        } catch (GitOperationException failure) {
            throw new IllegalStateException("Cannot read Git blob", failure);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public void close() {
        subscription.close();
    }
}
