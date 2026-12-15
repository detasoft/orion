package pro.deta.orion.git.fileapi;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.util.Subscription;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Owns a Git file and its dispatcher handler, reporting revisions whose file content changed. */
public final class GitFileEvents implements AutoCloseable {
    private final UUID id = UUID.randomUUID();
    private final GitFile file;
    private final Subscription subscription;

    public GitFileEvents(GitFile file) {
        this.file = Objects.requireNonNull(file, "file");
        subscription = file.events().subscribe(RepositoryRefChanged.class, this::accept);
    }

    public GitFile file() {
        return file;
    }

    public OrionEventManager events() {
        return file.events();
    }

    public boolean matches(GitFileChanged event) {
        return id.equals(event.source());
    }

    private void accept(RepositoryRefChanged event) {
        if (!file.matches(event)) return;
        if (event.type() == RepositoryRefChanged.Type.DELETED) {
            warn("Ref was deleted; skipping file notification", null);
            return;
        }
        CommitId revision = event.commit();
        try {
            Optional<CommitId> previous = event.previousCommit();
            if (!Objects.equals(file.objectId(previous.orElse(null)), file.objectId(revision))) {
                event.publish(new GitFileChanged(id, previous, revision));
            }
        } catch (GitOperationException | RuntimeException failure) {
            warn("Cannot inspect file change at " + revision, failure);
        }
    }

    private void warn(String message, Exception failure) {
        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, file + ": " + message, failure);
    }

    @Override
    public void close() {
        subscription.close();
    }
}
