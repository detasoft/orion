package pro.deta.orion.git.fileapi;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.GitRef;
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
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * A file bound to one repository, ref and path. Current revisions refresh the source.
 * Pinned reads use the retained repository. {@link #isCurrent} accepts equal blob IDs or two absent files.
 * Changing a file to a symlink without changing its blob passes this check but conflicts with {@link #write}.
 * Writes allow unrelated branch changes and publish against the observed head.
 * GitFileEvents owns change handling.
 */
public final class GitFile {
    private final NativeGitRepositoryProvider provider;
    private final String repositoryName;
    private final String ref;
    private final Path path;

    public GitFile(NativeGitRepositoryProvider provider, String repositoryName, String ref, String path) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.repositoryName = Objects.requireNonNull(repositoryName, "repositoryName");
        this.path = GitFileApiSupport.gitPath(path);
        this.ref = provider.openForRead(repositoryName).valueOrFailure("Cannot open Git file repository")
                .ref(ref).id().value();
    }

    public Optional<CommitId> revision() {
        NativeGitRepository repository = provider.openForRead(repositoryName)
                .valueOrFailure("Cannot open Git file repository");
        try {
            return repository.ref(ref).head().map(revision -> new CommitId(revision.value()));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public byte[] read(CommitId revision) throws IOException {
        Objects.requireNonNull(revision, "revision");
        try (GitFileAccess files = provider.retained(repositoryName).eventSource()
                .openFiles(new VcRevision.Stored(revision.toHex()))) {
            return files.entry(path).readBytes();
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
        GitRef branch = repository.ref(ref);
        try (GitFileAccess files = branch.openOrEmpty()) {
            CommitId current = files.baseRevision() instanceof VcRevision.Stored stored
                    ? new CommitId(stored.value()) : null;
            GitEntry entry = files.entry(path);
            TreeEntry currentFile = entry.fileOrNull();
            if (!Objects.equals(current, expectedRevision) && !sameFile(currentFile, fileEntry(expectedRevision))) {
                throw new GitRefConflictException(new RefUpdate(new RefId(ref),
                        Optional.ofNullable(expectedRevision), Optional.ofNullable(current)),
                        Optional.ofNullable(current));
            }
            entry.writeImplicit(currentFile, bytes);
            VcRevision.Stored created = files.commit(metadata);
            branch.update(files.baseRevision(), created);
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
        try (GitFileAccess files = provider.retained(repositoryName).eventSource()
                .openFiles(new VcRevision.Stored(revision.toHex()))) {
            return files.entry(path).fileOrNull();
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
        return repositoryName + ":" + ref + "/" + path.toString().replace(java.io.File.separatorChar, '/');
    }
}
