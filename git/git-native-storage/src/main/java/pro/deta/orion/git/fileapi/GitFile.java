package pro.deta.orion.git.fileapi;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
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
import java.util.function.Supplier;

/**
 * A file bound to an open repository or a registered name, ref and path.
 * Named files resolve their binding for each operation. Current revisions refresh the source.
 * Pinned reads use the retained repository. {@link #isCurrent} accepts equal blob IDs or two absent files.
 * Changing a file to a symlink without changing its blob passes this check but conflicts with {@link #write}.
 * Writes allow unrelated branch changes and publish against the observed head.
 * Change detection compares pinned commits on a single repository without refreshing the ref.
 */
public final class GitFile {
    private final Supplier<NativeGitRepository> retained;
    private final Supplier<NativeGitRepository> reader;
    private final Supplier<NativeGitRepository> writer;
    private final String repositoryName;
    private final String ref;
    private final Path path;

    public GitFile(NativeGitRepositoryProvider provider, GitRef ref, String path) {
        Objects.requireNonNull(provider, "provider");
        this.repositoryName = ref.repositoryName();
        this.ref = ref.id().value();
        this.path = GitFileApiSupport.gitPath(path);
        retained = () -> provider.retained(repositoryName);
        reader = () -> provider.openForRead(repositoryName).valueOrFailure("Cannot open Git file repository");
        writer = () -> provider.openForWrite(repositoryName).valueOrFailure("Cannot open Git file repository");
    }

    public GitFile(NativeGitRepository repository, VcRevision.Ref ref, String path) {
        this.repositoryName = repository.name();
        this.ref = ref.value();
        this.path = GitFileApiSupport.gitPath(path);
        retained = () -> repository;
        reader = () -> {
            repository.refresh();
            return repository;
        };
        writer = reader;
    }

    public Optional<CommitId> revision() {
        NativeGitRepository repository = reader.get();
        try {
            return repository.ref(ref).head().map(revision -> new CommitId(revision.value()));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public byte[] read(CommitId revision) throws IOException {
        Objects.requireNonNull(revision, "revision");
        try (GitFileAccess files = retained.get().eventSource()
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
        Objects.requireNonNull(revision, "revision");
        return fileEntry(retained.get().eventSource(), revision) != null;
    }

    public CommitId write(CommitId expectedRevision, byte[] bytes, VcChangeDescription metadata)
            throws IOException {
        Objects.requireNonNull(bytes, "bytes");
        NativeGitRepository repository = writer.get();
        GitRef branch = repository.ref(ref);
        try (GitFileAccess files = branch.openOrEmpty()) {
            CommitId current = files.baseRevision() instanceof VcRevision.Stored stored
                    ? new CommitId(stored.value()) : null;
            GitEntry entry = files.entry(path);
            TreeEntry currentFile = entry.fileOrNull();
            if (!Objects.equals(current, expectedRevision)
                    && !sameFile(currentFile, fileEntry(repository.eventSource(), expectedRevision))) {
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
        return retained.get().events();
    }

    boolean contentChanged(RepositoryRefChanged change) throws GitOperationException {
        if (!ref.equals(change.ref().value()) || change.type() == RepositoryRefChanged.Type.DELETED) {
            return false;
        }
        NativeGitRepository source = retained.get().eventSource();
        return source.repositoryId().equals(change.repositoryId())
                && !sameContent(source, change.previousCommit().orElse(null), change.commit());
    }

    private static boolean sameFile(TreeEntry current, TreeEntry expected) {
        if (current == null || expected == null) return current == expected;
        return (current.mode() == FileMode.SYMLINK) == (expected.mode() == FileMode.SYMLINK)
                && current.objectId().equals(expected.objectId());
    }

    private boolean sameContent(NativeGitRepository source, CommitId before, CommitId after)
            throws GitOperationException {
        if (Objects.equals(before, after)) return true;
        TreeEntry previous = fileEntry(source, before);
        TreeEntry current = fileEntry(source, after);
        if (previous == null || current == null) return previous == current;
        return previous.objectId().equals(current.objectId());
    }

    private TreeEntry fileEntry(NativeGitRepository source, CommitId revision) throws GitOperationException {
        if (revision == null) return null;
        try (GitFileAccess files = source.openFiles(new VcRevision.Stored(revision.toHex()))) {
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
        return sameContent(retained.get().eventSource(), revision, current);
    }

    @Override
    public String toString() {
        return repositoryName + ":" + ref + "/" + path.toString().replace(java.io.File.separatorChar, '/');
    }
}
