package pro.deta.orion.git.fileapi;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import pro.deta.orion.git.parser.v2.data.FileMode;
import org.junit.jupiter.api.extension.RegisterExtension;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged.Type;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.VcResourceModified;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitFileBindingTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    private static final String REF = "refs/heads/main";
    private static final VcChangeDescription METADATA = new VcChangeDescription(VcChangeAuthor.EMPTY, "update");

    @ParameterizedTest
    @CsvSource({"EXECUTABLE_FILE, EXECUTABLE_FILE", "EXECUTABLE_FILE, REGULAR_FILE",
            "REGULAR_FILE, EXECUTABLE_FILE", "REGULAR_FILE, SYMLINK", "SYMLINK, REGULAR_FILE",
            "SYMLINK, SYMLINK"})
    void comparesKindsAndPreservesCurrentMode(FileMode before, FileMode after) throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(runtime.events());
        runtime.own(provider);
        NativeGitRepository repository = provider.create("repository").valueOrFailure("create repository");
        GitFile file = new GitFile(provider, repository.ref("main"), "material");
        seed(repository, REF);
        CommitId first;
        try (GitFileAccess files = repository.ref(REF).open()) {
            files.entry("material").write(before, bytes("target"));
            VcRevision.Stored commit = files.commit(METADATA);
            repository.ref(REF).update(files.baseRevision(), commit);
            first = new CommitId(commit.value());
        }
        try (GitFileAccess files = repository.ref(REF).open()) {
            files.entry("material").write(after, bytes("target"));
            files.entry("other").write(bytes("neighbor"));
            repository.ref(REF).update(files.baseRevision(), files.commit(METADATA));
        }
        CommitId current = file.revision().orElseThrow();
        assertThat(file.read(current)).isEqualTo(bytes("target"));
        if ((before == FileMode.SYMLINK) != (after == FileMode.SYMLINK)) {
            assertThatThrownBy(() -> file.write(first, bytes("updated"), METADATA))
                    .isInstanceOf(GitRefConflictException.class);
            assertThat(file.revision()).contains(current);
        } else if (after == FileMode.SYMLINK) {
            assertThatThrownBy(() -> file.write(first, bytes("updated"), METADATA))
                    .isInstanceOf(GitOperationException.class).hasMessageContaining("material");
            assertThat(file.revision()).contains(current);
        } else {
            CommitId updated = file.write(first, bytes("updated"), METADATA);
            assertThat(file.read(updated)).isEqualTo(bytes("updated"));
            try (GitFileAccess files = repository.ref(REF).open()) {
                assertThat(files.root().list().getFirst().mode()).isEqualTo(after);
                assertThat(files.entry("other").readBytes()).isEqualTo(bytes("neighbor"));
            }
        }
    }

    @Test
    void reportsBranchCreationUpdateAndDeletionWithExactCommits() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(runtime.events());
        runtime.own(provider);
        NativeGitRepository repository = provider.create("repository").valueOrFailure("create repository");
        GitFile file = new GitFile(provider, repository.ref(REF), "material");
        List<RepositoryRefChanged> changes = new CopyOnWriteArrayList<>();
        runtime.own(runtime.events().subscribe(RepositoryRefChanged.class, changes::add));

        GitBlobStorage store = new GitBlobStorage(file);
        runtime.own(store);
        List<VcRevision> notifications = observe(store);
        CommitId first = seed(repository, REF);
        CommitId second = file.write(first, bytes("second"), METADATA);
        GitOperationException.requireSuccess(
                List.of(repository.updateRef(RefUpdate.fromWire(REF, second.toHex(), "0".repeat(40)))));
        runtime.awaitEvents();

        assertThat(changes).extracting(RepositoryRefChanged::type)
                .containsExactly(Type.CREATED, Type.UPDATED, Type.DELETED);
        assertThat(changes).allSatisfy(change -> {
            assertThat(change.repositoryId()).isEqualTo(repository.repositoryId());
            assertThat(change.ref().value()).isEqualTo(REF);
        });
        assertThat(changes.getFirst().previousCommit()).isEmpty();
        assertThat(changes.getFirst().commit()).isEqualTo(first);
        assertThat(changes.get(1).previousCommit()).contains(first);
        assertThat(changes.get(1).commit()).isEqualTo(second);
        assertThat(changes.getLast().previousCommit()).contains(second);
        assertThatThrownBy(changes.getLast()::commit).isInstanceOf(IllegalStateException.class);
        assertThat(file.contentChanged(changes.getLast())).isFalse();
        assertThat(notifications).containsExactly(new VcRevision.Stored(second.toHex()));
    }

    @Test
    void ignoresLateEventsAfterRebindingToAnotherRepositoryWithTheSameName() throws Exception {
        NativeGitRepositoryProvider left = NativeGitRepositoryProvider.inMemory(runtime.events());
        NativeGitRepositoryProvider right = NativeGitRepositoryProvider.inMemory(runtime.events());
        runtime.own(left);
        runtime.own(right);
        NativeGitRepository original = left.create("same").valueOrFailure("create original");
        NativeGitRepository replacement = right.create("same").valueOrFailure("create replacement");
        GitFile file = new GitFile(left, original.ref(REF), "material");
        CommitId first = seed(replacement, REF);
        CommitId second = new GitFile(right, replacement.ref(REF), "material")
                .write(first, bytes("second"), METADATA);
        runtime.awaitEvents();

        try (GitBlobStorage store = new GitBlobStorage(file)) {
            List<VcRevision> revisions = observe(store);
            left.bind("same", replacement);
            RefUpdate update = RefUpdate.fromWire(REF, first.toHex(), second.toHex());
            runtime.events().publishAndWait(REF, new RepositoryRefChanged(original.repositoryId(), update));
            assertThat(revisions).isEmpty();
            runtime.events().publishAndWait(REF, new RepositoryRefChanged(replacement.repositoryId(), update));
            assertThat(revisions).containsExactly(new VcRevision.Stored(second.toHex()));
        }
    }

    @Test
    void readsPinnedRevisionsAndRejectsStalePublication() throws Exception {
        AtomicInteger opens = new AtomicInteger();
        NativeGitRepositoryProvider provider = new NativeGitRepositoryProvider(
                pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.inMemory(runtime.events())) {
            @Override
            public pro.deta.orion.util.Result<NativeGitRepository> openForRead(String name) {
                opens.incrementAndGet();
                return super.openForRead(name);
            }
        };
        runtime.own(provider);
        NativeGitRepository repository = provider.create("repository").valueOrFailure("create repository");
        GitFile file = new GitFile(provider, repository.ref("main"), "config/material");
        assertThat(opens).hasValue(0);
        assertThat(file.revision()).isEmpty();
        assertThat(opens).hasValue(1);
        CommitId first = file.write(null, bytes("first"), METADATA);
        CommitId second = file.write(first, bytes("second"), METADATA);
        int refreshed = opens.get();
        assertThat(file.read(first)).isEqualTo(bytes("first"));
        assertThat(file.read(second)).isEqualTo(bytes("second"));
        assertThat(opens).hasValue(refreshed);
        assertThatThrownBy(() -> file.write(first, bytes("stale"), METADATA))
                .isInstanceOf(GitRefConflictException.class);
        assertThat(file.revision()).contains(second);
        GitOperationException.requireSuccess(
                List.of(repository.updateRef(RefUpdate.fromWire(REF, second.toHex(), "0".repeat(40)))));
        assertThatThrownBy(() -> file.write(second, bytes("stale after deletion"), METADATA))
                .isInstanceOfSatisfying(GitRefConflictException.class,
                        conflict -> assertThat(conflict.actual()).isEmpty());
        assertThat(file.revision()).isEmpty();
        assertThat(file.read(second)).isEqualTo(bytes("second"));
    }

    @Test
    void notifiesOnlyForThisFileIncludingDeletionAndDetachesOnClose() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(runtime.events());
        runtime.own(provider);
        NativeGitRepository repository = provider.create("repository").valueOrFailure("create repository");
        GitFile file = new GitFile(provider, repository.ref("main"), "material");
        CommitId first = file.write(seed(repository, REF), bytes("first"), METADATA);
        runtime.awaitEvents();
        List<VcRevision> changes;
        CommitId deleted;
        try (GitBlobStorage store = new GitBlobStorage(file)) {
            changes = observe(store);
            try (GitFileAccess access = repository.ref(REF).open()) {
                access.entry("other").write(bytes("unrelated"));
                VcRevision.Stored commit = access.commit(METADATA);
                repository.ref(REF).update(access.baseRevision(), commit);
            }
            seed(repository, "refs/heads/other");
            try (GitFileAccess access =
                    repository.ref("refs/heads/other").open()) {
                access.entry("material").write(bytes("other branch"));
                VcRevision.Stored commit = access.commit(METADATA);
                repository.ref("refs/heads/other").update(access.baseRevision(), commit);
            }
            NativeGitRepository other = provider.create("other").valueOrFailure("create other repository");
            seed(other, REF);
            try (GitFileAccess access = other.ref(REF).open()) {
                access.entry("material").write(bytes("other repository"));
                VcRevision.Stored commit = access.commit(METADATA);
                other.ref(REF).update(access.baseRevision(), commit);
            }
            runtime.awaitEvents();
            assertThat(changes).isEmpty();
            assertThat(file.isCurrent(first)).isTrue();
            CommitId second = file.write(first, bytes("second"), METADATA);
            assertThat(file.isCurrent(first)).isFalse();
            try (GitFileAccess access = repository.ref(REF).open()) {
                access.entry("material").delete();
                VcRevision.Stored created = access.commit(METADATA);
                repository.ref(REF).update(access.baseRevision(), created);
                deleted = new CommitId(created.value());
            }
            runtime.awaitEvents();
            assertThat(changes).containsExactly(
                    new VcRevision.Stored(second.toHex()), new VcRevision.Stored(deleted.toHex()));
            assertThat(file.read(first)).isEqualTo(bytes("first"));
        }
        file.write(deleted, bytes("restored"), METADATA);
        runtime.awaitEvents();
        assertThat(changes).hasSize(2);
    }

    private List<VcRevision> observe(GitBlobStorage store) {
        List<VcRevision> revisions = new CopyOnWriteArrayList<>();
        runtime.own(runtime.events().subscribe(VcResourceModified.class, event -> {
            if (store.id().equals(event.resourceId())) revisions.add(event.revision());
        }));
        return revisions;
    }

    private static CommitId seed(NativeGitRepository repository, String ref) throws Exception {
        pro.deta.orion.git.parser.v2.id.ObjectId tree = repository.writeObject(
                pro.deta.orion.git.parser.v2.data.GitObjectType.TREE, new byte[0]);
        pro.deta.orion.git.parser.v2.id.ObjectId commit = repository.writeObject(
                pro.deta.orion.git.parser.v2.data.GitObjectType.COMMIT,
                bytes("tree " + tree.toHex() + "\nauthor Test <test@example.invalid> 1 +0000\n"
                        + "committer Test <test@example.invalid> 1 +0000\n\nseed\n"));
        pro.deta.orion.git.nativestorage.GitOperationException.requireSuccess(
                List.of(repository.updateRef(RefUpdate.fromWire(ref, "0".repeat(40), commit.toHex()))));
        return new CommitId(commit.toHex());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
