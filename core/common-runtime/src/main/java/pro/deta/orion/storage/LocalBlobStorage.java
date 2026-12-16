package pro.deta.orion.storage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcModificationException;
import pro.deta.orion.util.VcRevision;

import java.nio.file.Path;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;

public class LocalBlobStorage extends BlobStorage {
    private final Path path;

    public LocalBlobStorage(Path path, OrionEventManager events) {
        super(events);
        this.path = LocalBlobStorageSupport.location(path);
    }

    @Override
    protected BlobStorageOperations createOperation(VcRevision.ReadTarget target) {
        byte[] initial;
        try {
            initial = LocalBlobStorageSupport.readContent(path, target);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot read local blob: " + path, failure);
        }
        VcRevision base = initial == null ? new VcRevision.Absent()
                : new VcRevision.Stored(BlobRevisions.sha256(initial));
        return new BlobStorageOperations(base) {
            private byte[] content = initial;

            @Override
            public byte[] readContent() {
                if (content == null) throw new UncheckedIOException(new FileNotFoundException("Blob is absent"));
                return Arrays.copyOf(content, content.length);
            }

            @Override
            public void write(byte[] bytes) {
                byte[] copy = Arrays.copyOf(bytes, bytes.length);
                if (content != null && content != initial) Arrays.fill(content, (byte) 0);
                content = copy;
            }

            @Override
            protected VcRevision.Stored commitChanges(VcChangeDescription description) throws IOException {
                if (content == initial && revision() instanceof VcRevision.Stored stored) return stored;
                if (content == null) throw new IllegalStateException("No blob content prepared");
                VcRevision actual = LocalBlobStorageSupport.revision(path);
                if (!revision().equals(actual)) throw new VcModificationException(revision(), actual);
                VcRevision.Stored revision = new VcRevision.Stored(BlobRevisions.sha256(content));
                LocalBlobStorageSupport.write(path, content);
                return revision;
            }

            @Override
            protected void afterCommit(VcRevision.Stored committed) {
                publishChange(revision(), committed);
            }

            @Override
            public void close() {
                if (initial != null) Arrays.fill(initial, (byte) 0);
                if (content != null && content != initial) Arrays.fill(content, (byte) 0);
            }
        };
    }
}
