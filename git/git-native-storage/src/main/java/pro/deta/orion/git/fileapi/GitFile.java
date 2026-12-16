package pro.deta.orion.git.fileapi;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;


import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.Optional;

/**
 * A file bound to one repository, ref and path. Current revisions refresh the source;
 * pinned reads use the retained repository. Writes compare file kinds and object IDs, allowing unrelated
 * branch changes, then publish against the observed head. GitFileEvents owns change handling.
 */
public final class GitFile {
    private final NativeGitRepositoryProvider provider;
    private final String repositoryName;
    private final String ref;
    private final String path;

    public GitFile(NativeGitRepositoryProvider provider, String repositoryName, String ref, String path) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.repositoryName = Objects.requireNonNull(repositoryName, "repositoryName");
        this.ref = GitFileApiSupport.branchRefName(ref);
        this.path = GitFileApiSupport.gitPath(path);
        provider.openForRead(repositoryName).valueOrFailure("Cannot open Git file repository");
    }

    public Optional<CommitId> revision() {
        NativeGitRepository repository = provider.openForRead(repositoryName)
                .valueOrFailure("Cannot open Git file repository");
        String revision = repository.refs().get(ref);
        return revision == null ? Optional.empty() : Optional.of(new CommitId(revision));
    }

    public byte[] read(CommitId revision) throws IOException {
        Objects.requireNonNull(revision, "revision");
        try (GitFileAccess files = provider.retained(repositoryName).eventSource().files()
                .open(new VcRevision.Stored(revision.toHex()))) {
            return files.readBytes(path);
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        } catch (IllegalStateException failure) {
            if (failure.getCause() instanceof GitOperationException gitFailure) throw gitFailure;
            throw failure;
        }
    }

    public boolean exists(CommitId revision) throws GitOperationException {
        return objectId(Objects.requireNonNull(revision, "revision")) != null;
    }

    public CommitId write(CommitId expectedRevision, byte[] bytes, VcChangeDescription metadata)
            throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        NativeGitRepository repository = provider.openForWrite(repositoryName)
                .valueOrFailure("Cannot open Git file repository");
        VcRevision.Ref branch = repository.ref(ref);
        VcRevision.ReadTarget base = repository.index().withAccess(access -> access.findRef(new RefId(branch.value()))
                .<VcRevision.ReadTarget>map(id -> new VcRevision.Stored(id.toHex(), Optional.of(branch)))
                .orElseGet(() -> new VcRevision.Absent(Optional.of(branch))));
        try (GitFileAccess files = repository.files().open(base)) {
            CommitId current = files.revision() instanceof VcRevision.Stored stored
                    ? new CommitId(stored.value()) : null;
            TreeEntry entry = files.fileEntryOrNull(path);
            if (!Objects.equals(current, expectedRevision) && !sameFile(entry, fileEntry(expectedRevision))) {
                throw new GitRefConflictException(new RefUpdate(new RefId(ref),
                        Optional.ofNullable(expectedRevision), Optional.ofNullable(current)),
                        Optional.ofNullable(current));
            }
            FileMode mode = entry == null ? FileMode.REGULAR_FILE : entry.mode();
            if (mode == FileMode.SYMLINK) {
                throw new GitOperationException("Explicit mode required for symlink: " + path);
            }
            files.write(path, mode, bytes);
            VcRevision.Stored created = files.commit(metadata);
            repository.updateRef(files.revision(), created);
            return new CommitId(created.value());
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        } catch (IllegalStateException failure) {
            if (failure.getCause() instanceof GitOperationException gitFailure) throw gitFailure;
            throw failure;
        }
    }

    public OrionEventManager events() {
        return provider.retained(repositoryName).events();
    }

    boolean matches(RepositoryRefChanged event) {
        return ref.equals(event.ref().value())
                && event.repositoryId().equals(provider.retained(repositoryName).repositoryId());
    }

    private static boolean sameFile(TreeEntry current, TreeEntry expected) {
        if (current == null || expected == null) return current == expected;
        return (current.mode() == FileMode.SYMLINK) == (expected.mode() == FileMode.SYMLINK)
                && current.objectId().equals(expected.objectId());
    }

    ObjectId objectId(CommitId revision) throws GitOperationException {
        TreeEntry entry = fileEntry(revision);
        return entry == null ? null : entry.objectId();
    }

    private TreeEntry fileEntry(CommitId revision) throws GitOperationException {
        if (revision == null) return null;
        try (GitFileAccess files = provider.retained(repositoryName).eventSource().files()
                .open(new VcRevision.Stored(revision.toHex()))) {
            return files.fileEntryOrNull(path);
        } catch (GitOperationException failure) {
            throw failure;
        } catch (IOException | UncheckedIOException failure) {
            throw new GitOperationException("Cannot read Git file identity", failure);
        } catch (IllegalStateException failure) {
            if (failure.getCause() instanceof GitOperationException gitFailure) throw gitFailure;
            throw failure;
        }
    }

    public boolean isCurrent(CommitId revision) throws GitOperationException {
        CommitId current = revision().orElse(null);
        return Objects.equals(revision, current) || Objects.equals(objectId(revision), objectId(current));
    }

    @Override
    public String toString() {
        return repositoryName + ":" + ref + "/" + path;
    }
}
