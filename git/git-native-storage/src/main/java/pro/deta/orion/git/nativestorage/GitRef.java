package pro.deta.orion.git.nativestorage;

import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.util.CheckedFunction;
import pro.deta.orion.util.VcRevision;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A repository-bound ref. Opening pins its direct target, and publication checks that exact expectation.
 * openOrEmpty starts from an absent base only when the ref is missing. Only publication creates the ref.
 * Handles use object identity. Compare id() for the logical ref name within a repository.
 */
public final class GitRef {
    private final NativeGitRepository repository;
    private final VcRevision.Ref id;

    GitRef(NativeGitRepository repository, String name) {
        this.repository = repository;
        Objects.requireNonNull(name, "name");
        id = new VcRevision.Ref(name.startsWith("refs/") ? name : "refs/heads/" + name);
        new RefId(id.value()).requireFullName();
    }

    public String repositoryName() {
        return repository.name();
    }

    public VcRevision.Ref id() {
        return id;
    }

    private Optional<ObjectId> target() throws IOException {
        return repository.findRef(new RefId(id.value()));
    }

    public Optional<VcRevision.Stored> head() throws IOException {
        return target().map(value -> new VcRevision.Stored(value.toHex(), Optional.of(id)));
    }

    public GitFile file(String path) {
        return new GitFile(repository, id, path);
    }

    public GitFileAccess open() throws IOException {
        return repository.openFiles(head().orElseThrow(() -> new FileNotFoundException(
                "Ref not found: " + id.value())));
    }

    public GitFileAccess openOrEmpty() throws IOException {
        Optional<VcRevision.Stored> head = head();
        return repository.openFiles(head.isPresent() ? head.get() : new VcRevision.Absent(Optional.of(id)));
    }

    public <T, E extends Exception> T read(CheckedFunction<GitFileAccess, T, E> action) throws IOException, E {
        try (GitFileAccess files = open()) {
            return action.apply(files);
        }
    }

    public void createAt(VcRevision.Stored commit) throws IOException {
        update(new VcRevision.Absent(Optional.of(id)), commit);
    }

    public void update(VcRevision expected, VcRevision.Stored commit) throws IOException {
        VcRevision.Ref source = expected.ref()
                .orElseThrow(() -> new IllegalArgumentException("Missing source ref"));
        if (!source.equals(id)) {
            throw new IllegalArgumentException("Expected " + id.value() + ", got " + source.value());
        }
        Optional<ObjectId> old = expected instanceof VcRevision.Stored stored
                ? Optional.of(new ObjectId(stored.value())) : Optional.empty();
        RefUpdate update = new RefUpdate(new RefId(id.value()), old, Optional.of(new ObjectId(commit.value())));
        RefUpdateResult result = repository.updateRef(update);
        if (result.status() == RefUpdateResult.Status.EXPECTED_OLD_MISMATCH) {
            Optional<ObjectId> actual;
            try {
                actual = target();
            } catch (IOException | RuntimeException failure) {
                throw new GitRefConflictException(update, failure);
            }
            throw new GitRefConflictException(update, actual);
        }
        GitOperationException.requireSuccess(List.of(result));
    }
}
