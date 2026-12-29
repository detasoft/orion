package pro.deta.orion.git.nativestorage;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.event.type.OrionEvent;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.util.VcRevision;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.git.parser.v2.id.RefId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;

import pro.deta.orion.git.parser.v2.data.Head;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import pro.deta.orion.test.integration.git.FileTestSupport;

class NativeGitRepositoryTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String NULL_ID = "0".repeat(40);

    @Test
    void manuallyRegistersCreatedRepository() {
        String name = "demo";
        GitRepositories repositories = new GitRepositories();
        try (GitStorage storage = GitStorage.inMemory(testRuntime.events());
             GitRepositoryFactory factory = new GitRepositoryFactory(storage, Map.of()); repositories) {
            NativeGitRepository repository = factory.create(
                    RepositoryName.parse(name), storage).valueOrFailure("create");
            assertThat(repositories.isRegistered(name)).isFalse();

            repositories.register(name, repository);

            assertThat(repositories.find(name).valueOrFailure("find")).isSameAs(repository);
        }
    }

    @Test
    void normalizesNestedUnicodePathsForReadingAndSaving() throws Exception {
        try (NativeGitRepository repository = repository()) {
            byte[] file = "content".getBytes(StandardCharsets.UTF_8);
            FileTestSupport.initialize(repository, "topic");
            try (GitFileAccess fileAccess = repository.ref("topic").open()) {
                fileAccess.entry("./café//résumé.txt").write(file);
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "create"));
                repository.ref("topic").update(fileAccess.baseRevision(), commit);
            }

            assertThat(
                            repository.ref("refs/heads/topic").<byte[], Exception>read(
                                            opened -> opened.entry("café/./résumé.txt").readBytes()))
                    .isEqualTo(file);
            assertThatThrownBy(
                            () ->
                                    repository.ref("topic").read(
                                                    opened -> opened.entry("missing").readBytes()))
                    .isInstanceOf(GitRepositoryFileNotFoundException.class);
            assertThatThrownBy(() -> repository.ref("missing").open())
                    .isInstanceOf(java.io.FileNotFoundException.class)
                    .hasMessage("Ref not found: refs/heads/missing");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"../file", "nested/../file", "/absolute", "."})
    void rejectsInvalidPathsForReadingAndSaving(String path) throws Exception {
        try (NativeGitRepository repository = repository()) {
            byte[] file = new byte[]{1};
            FileTestSupport.initialize(repository, "main");
            try (GitFileAccess fileAccess = repository.ref("main").open()) {
                fileAccess.entry("file").write(file);
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "create"));
                repository.ref("main").update(fileAccess.baseRevision(), commit);
            }

            assertThatThrownBy(
                            () ->
                                    repository.ref("main").read(
                                                    opened -> opened.entry(path).readBytes()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(
                            () -> {
                                FileTestSupport.initialize(repository, "main");
                                try (GitFileAccess fileAccess =
                                        repository.ref("main").open()) {
                                    fileAccess.entry(path).write(file);
                                    VcRevision.Stored commit = fileAccess.commit(
                                            new VcChangeDescription(
                                                    VcChangeAuthor.EMPTY, "invalid"));
                                    repository.ref("main").update(fileAccess.baseRevision(), commit);
                                }
                            })
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid file\0", "100600 file\0", "100644 file\0", "100644 \0"})
    void rejectsMalformedTreeEntriesForReadingAndSaving(String rawTree) {
        try (NativeGitRepository repository = repository()) {
            ObjectId tree = repository.writeObject(GitObjectType.TREE, rawTree.getBytes(StandardCharsets.UTF_8));
            ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                    ("tree " + tree.toHex() + "\n\nmalformed tree\n").getBytes(StandardCharsets.UTF_8));
            repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, commit.toHex()));
            assertThatThrownBy(
                            () ->
                                    repository.ref("main").read(
                                                    opened -> opened.entry("file").readBytes()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(GitOperationException.class)
                    .cause()
                    .hasMessageContaining("Malformed tree entry");
            assertThatThrownBy(
                            () ->
                                    FileTestSupport.prepared(
                                            repository,
                                            "main",
                                            "update",
                                            VcChangeAuthor.EMPTY,
                                            fileAccess -> {
                                                fileAccess.entry("other").write(new byte[] {1});
                                                return null;
                                            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(GitOperationException.class)
                    .cause()
                    .hasMessageContaining("Malformed tree entry");
        }
    }

    @Test
    void rejectsMissingRootTreeForReadingAndSaving() {
        try (NativeGitRepository repository = repository()) {
            ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                    "author A <a@b> 0 +0000\n\nmissing tree\n".getBytes(StandardCharsets.UTF_8));
            repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, commit.toHex()));
            assertThatThrownBy(
                            () ->
                                    repository.ref("main").read(
                                                    opened -> opened.entry("file").readBytes()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(GitOperationException.class)
                    .cause()
                    .hasMessageContaining("Commit is missing root tree");
            assertThatThrownBy(
                            () ->
                                    FileTestSupport.prepared(
                                            repository,
                                            "main",
                                            "update",
                                            VcChangeAuthor.EMPTY,
                                            fileAccess -> {
                                                fileAccess.entry("file").write(new byte[] {1});
                                                return null;
                                            }))
                    .isInstanceOf(IllegalStateException.class)
                    .hasCauseInstanceOf(GitOperationException.class)
                    .cause()
                    .hasMessageContaining("Commit is missing root tree");
        }
    }

    @Test
    void exposesIdentityAndFreshRefSnapshots() throws Exception {
        try (NativeGitRepository repository = repository()) {
            assertThat(repository.name()).isEqualTo("demo.git");
            assertThat(repository.index().getHEAD()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/main")));
            Map<String, String> before = repository.refs();
            ObjectId blob = repository.writeObject(GitObjectType.BLOB, "published".getBytes(StandardCharsets.UTF_8));
            RefUpdateResult result = repository.updateRef(
                    RefUpdate.fromWire("refs/heads/main", NULL_ID, blob.toHex()));
            assertThat(result.status()).isEqualTo(RefUpdateResult.Status.APPLIED);
            assertThat(before).isEmpty();
            assertThat(repository.refs()).containsExactlyEntriesOf(Map.of("refs/heads/main", blob.toHex()));
            assertThat(repository.readObject(blob)).isPresent();
        }
    }

    @Test
    void publishesConcurrentRefChangesInCommitOrderWithoutDelay() throws Exception {
        assertCommitOrder(false);
    }

    @Test
    void publishesConcurrentRefChangesInCommitOrderWhenFirstPublicationIsDelayed() throws Exception {
        assertCommitOrder(true);
    }

    private static void assertCommitOrder(boolean delayFirstPublication) throws Exception {
        RefRace race = new RefRace(delayFirstPublication);
        race.run(RefRace.MAIN, false);
        assertThat(race.changes).extracting(RepositoryRefChanged::commit)
                .containsExactly(race.first, race.second);
        assertThat(race.changes).extracting(RepositoryRefChanged::previousCommit)
                .containsExactly(Optional.of(race.initial), Optional.of(race.first));
    }

    @Test
    void allowsIndependentRefsToPublishConcurrently() throws Exception {
        RefRace race = new RefRace(true);
        race.run("refs/heads/topic", false);
        assertThat(race.changes).extracting(change -> change.ref().value())
                .containsExactly("refs/heads/topic", RefRace.MAIN);
    }

    @Test
    void doesNotPublishRejectedConcurrentUpdates() throws Exception {
        RefRace race = new RefRace(true);
        race.run(RefRace.MAIN, true);
        assertThat(race.changes).extracting(RepositoryRefChanged::commit).containsExactly(race.first);
    }

    private static final class RefRace extends OrionEventManager {
        private static final String MAIN = "refs/heads/main";
        private final boolean delayFirstPublication;
        private final CountDownLatch publishing = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final List<RepositoryRefChanged> changes = new CopyOnWriteArrayList<>();
        private CommitId initial;
        private CommitId first;
        private CommitId second;

        private RefRace(boolean delayFirstPublication) {
            this.delayFirstPublication = delayFirstPublication;
        }

        @Override
        public void publish(Object key, OrionEvent event) {
            if (event instanceof RepositoryRefChanged change && change.commit().equals(first)) {
                if (!delayFirstPublication) {
                    super.publish(key, event);
                    publishing.countDown();
                    return;
                }
                publishing.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Publication stalled");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            super.publish(key, event);
        }

        private void run(String secondRef, boolean stale) throws Exception {
            boolean independent = !MAIN.equals(secondRef);
            try (NativeGitRepository repository = new NativeGitRepository(
                    "demo.git", new InMemoryStorage(), new InMemoryIndex(new RefId(MAIN)), this);
                    ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor()) {
                FileTestSupport.initialize(repository, MAIN);
                initial = new CommitId(repository.refs().get(MAIN));
                if (independent) FileTestSupport.initialize(repository, secondRef);
                first = commit(repository, initial, "first");
                CommitId base = independent || stale ? initial : first;
                second = commit(repository, base, "second");
                subscribe(RepositoryRefChanged.class, changes::add);
                onStart();
                Future<RefUpdateResult> a = writers.submit(() ->
                        repository.updateRef(RefUpdate.fromWire(MAIN, initial.toHex(), first.toHex())));
                Future<RefUpdateResult> b;
                try {
                    assertThat(publishing.await(5, TimeUnit.SECONDS)).isTrue();
                    b = writers.submit(() -> repository.updateRef(
                            RefUpdate.fromWire(secondRef, base.toHex(), second.toHex())));
                    if (independent) {
                        b.get(5, TimeUnit.SECONDS);
                        awaitIdle();
                        assertThat(changes).extracting(RepositoryRefChanged::commit).containsExactly(second);
                    } else {
                        try {
                            b.get(1, TimeUnit.SECONDS);
                        } catch (java.util.concurrent.TimeoutException waiting) {
                            // A serialized writer may wait for the first publication to finish.
                        }
                    }
                } finally {
                    release.countDown();
                }
                assertThat(a.get(5, TimeUnit.SECONDS).status()).isEqualTo(RefUpdateResult.Status.APPLIED);
                assertThat(b.get(5, TimeUnit.SECONDS).status()).isEqualTo(stale
                        ? RefUpdateResult.Status.EXPECTED_OLD_MISMATCH : RefUpdateResult.Status.APPLIED);
                awaitIdle();
            } finally {
                onStop();
            }
        }

        private static CommitId commit(NativeGitRepository repository, CommitId parent, String message)
                throws Exception {
            try (GitFileAccess files = repository.openFiles(new VcRevision.Stored(parent.toHex()))) {
                files.entry("file").write(message.getBytes(StandardCharsets.UTF_8));
                return new CommitId(files.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, message)).value());
            }
        }
    }

    @Test
    void reportsDirectAndPackRefUpdatesAfterPublication() throws Exception {
        try (NativeGitRepository repository = repository()) {
            ObjectId blob = repository.writeObject(GitObjectType.BLOB, "first".getBytes(StandardCharsets.UTF_8));
            List<RepositoryRefChanged> updates = new java.util.concurrent.CopyOnWriteArrayList<>();
            testRuntime.events().subscribe(RepositoryRefChanged.class, event -> {
                if (event.repositoryId().equals(repository.repositoryId())) updates.add(event);
            });
            repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, blob.toHex()));
            FileTestSupport.Prepared prepared = FileTestSupport.prepared(repository, "configuration",
                    "configuration", VcChangeAuthor.EMPTY, fileAccess -> {
                fileAccess.entry("config.txt").write(new byte[]{1});
                return null;
            });
            repository.publishPack(prepared.pack(), prepared.refUpdates(), true,
                    GitNativeRepositoryAccessHook.ALLOW_ALL);
            testRuntime.awaitEvents();
            assertThat(updates).extracting(update -> update.ref().value())
                    .containsExactlyInAnyOrder("refs/heads/main", "refs/heads/configuration");
        }
    }

    @Test
    void doesNotReportRejectedAtomicRefUpdates() {
        try (NativeGitRepository repository = repository()) {
            ObjectId blob = repository.writeObject(GitObjectType.BLOB, new byte[]{1});
            repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, blob.toHex()));
            testRuntime.awaitEvents();
            List<RepositoryRefChanged> updates = new ArrayList<>();
            testRuntime.events().subscribe(RepositoryRefChanged.class, event -> {
                if (event.repositoryId().equals(repository.repositoryId())) {
                    updates.add(event);
                }
            });
            List<RefUpdateResult> result = repository.updateRefs(List.of(
                    RefUpdate.fromWire("refs/heads/topic", NULL_ID, blob.toHex()),
                    RefUpdate.fromWire("refs/heads/main", "3".repeat(40), blob.toHex())), true);
            assertThat(result).extracting(RefUpdateResult::status).containsExactly(
                    RefUpdateResult.Status.ATOMIC_ABORTED, RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
            testRuntime.awaitEvents();
            assertThat(updates).isEmpty();
            assertThat(repository.refs()).doesNotContainKey("refs/heads/topic");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesFetchConflictAcrossAtomicAbortAndFailedLookup(boolean failedLookup) throws Exception {
        RefId main = new RefId("refs/heads/main");
        IOException failure = new IOException("index unavailable");
        try (NativeGitRepository local = new NativeGitRepository(
                "local", new InMemoryStorage(), new InMemoryIndex(main), testRuntime.events()) {
            @Override
            Optional<ObjectId> findRef(RefId ref) throws IOException {
                if (failedLookup) throw failure;
                return super.findRef(ref);
            }
        }) {
            ObjectId incoming = local.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId concurrent = local.writeObject(GitObjectType.BLOB, new byte[]{2});
            try (NativeGitRepository peer = new NativeGitRepository(
                    "peer", new InMemoryStorage(), new InMemoryIndex(main), testRuntime.events()) {
                @Override
                public void fetch(Fetch selection) throws IOException {
                    Map<String, String> advertised = new LinkedHashMap<>();
                    if (!failedLookup) advertised.put("refs/heads/topic", incoming.toHex());
                    advertised.put(main.value(), incoming.toHex());
                    assertThat(selection.wants(advertised)).isEmpty();
                    local.ref(main.value()).createAt(new VcRevision.Stored(concurrent.toHex()));
                }
            }) {
                assertThatThrownBy(() -> local.fetch(peer, name -> name))
                        .isInstanceOfSatisfying(GitRefConflictException.class, conflict -> {
                            assertThat(conflict.update().ref()).isEqualTo(main);
                            if (failedLookup) {
                                assertThat(conflict.getSuppressed()).containsExactly(failure);
                            } else {
                                assertThat(conflict.actual()).contains(concurrent);
                            }
                        });
                assertThat(local.refs()).isEqualTo(Map.of(main.value(), concurrent.toHex()));
            }
        }
    }

    @Test
    void validatesClosureAcrossStoredPacksAndRejectsMissingTree() {
        try (NativeGitRepository repository = repository()) {
            ObjectId tree = repository.writeObject(GitObjectType.TREE, new byte[0]);
            for (String treeId : List.of(tree.toHex(), "f".repeat(40))) {
                ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                        ("tree " + treeId + "\nauthor A <a@b> 0 +0000\n"
                                + "committer A <a@b> 0 +0000\n\ncommit\n").getBytes(StandardCharsets.UTF_8));
                assertThat(repository.hasCompleteObjectClosure(commit)).isEqualTo(treeId.equals(tree.toHex()));
            }
        }
    }

    @Test
    void repositorySavesFilesToNewBranchAndLoadsThemBack() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        NativeGitRepository repository = new NativeGitRepository(
                "demo.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());

        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write("initial acl".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initial acl"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("orion.xml").readBytes()))
                .isEqualTo("initial acl".getBytes(StandardCharsets.UTF_8));
        assertThat(repository.refs())
                .containsKey("refs/heads/main");
    }

    @Test
    void preparedFileUpdateDoesNotMoveRefUntilPublished() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        NativeGitRepository repository = new NativeGitRepository(
                "demo.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());

        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, "main", "prepared acl",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("orion.xml").write("prepared acl".getBytes(StandardCharsets.UTF_8));
            return null;
        });

        assertThat(repository.refs()).isEmpty();
        assertThat(repository.publishPack(
                update.pack(), update.refUpdates(), true, GitNativeRepositoryAccessHook.ALLOW_ALL))
                .extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.APPLIED);
        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("orion.xml").readBytes()))
                .isEqualTo("prepared acl".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void repositorySavesFilesOverExistingBranchContent() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        NativeGitRepository repository = new NativeGitRepository(
                "demo.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());

        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write("initial acl".getBytes(StandardCharsets.UTF_8));
            fileAccess.entry("nested/acl.xml").write("nested acl".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initial acl"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write("updated acl".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "updated acl"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("orion.xml").readBytes()))
                .isEqualTo("updated acl".getBytes(StandardCharsets.UTF_8));
        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("nested/acl.xml").readBytes()))
                .isEqualTo("nested acl".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void conditionalFileSaveRejectsAStaleVersionWithoutReplacingWinningContent() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        NativeGitRepository repository = new NativeGitRepository(
                "demo.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write("version one".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "version one"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String versionOne = repository.refs().get("refs/heads/main");
        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, "main", versionOne,
                "stale", VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("orion.xml").write("stale".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write("version two".getBytes(StandardCharsets.UTF_8));
            fileAccess.entry("winner.txt").write("winner".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "version two"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String versionTwo = repository.refs().get("refs/heads/main");

        List<RefUpdateResult> results = repository.publishPack(
                update.pack(), update.refUpdates(), true, GitNativeRepositoryAccessHook.ALLOW_ALL);

        assertThat(results).extracting(RefUpdateResult::status)
                .containsExactly(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
        assertThatThrownBy(() -> repository.requireSuccess(results))
                .isInstanceOfSatisfying(GitRefConflictException.class, conflict ->
                        assertThat(conflict.update()).isEqualTo(update.refUpdates().getFirst()));

        assertThat(repository.refs().get("refs/heads/main")).isEqualTo(versionTwo);
        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("orion.xml").readBytes()))
                .isEqualTo("version two".getBytes(StandardCharsets.UTF_8));
        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("winner.txt").readBytes()))
                .isEqualTo("winner".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void conditionalFileSaveRejectsStaleVersionAcrossProviders(@TempDir Path rootDirectory) throws Exception {
        NativeGitRepository first = GitStorage.file(rootDirectory, testRuntime.events())
                .create(RepositoryName.parse("demo")).valueOrFailure("repository");
        testRuntime.own(first);
        FileTestSupport.initialize(first, "main");
        try (GitFileAccess fileAccess = first.ref("main").open()) {
            fileAccess.entry("orion.xml").write("version one".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "version one"));
            first.ref("main").update(fileAccess.baseRevision(), commit);
        }

        NativeGitRepository second = GitStorage.file(rootDirectory, testRuntime.events())
                .open(RepositoryName.parse("demo")).valueOrFailure("repository");
        testRuntime.own(second);
        String versionOne = second.refs().get("refs/heads/main");
        FileTestSupport.Prepared update = FileTestSupport.prepared(second, "main", versionOne, "stale",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("orion.xml").write("stale".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        FileTestSupport.initialize(first, "main");
        try (GitFileAccess fileAccess = first.ref("main").open()) {
            fileAccess.entry("orion.xml").write("version two".getBytes(StandardCharsets.UTF_8));
            fileAccess.entry("winner.txt").write("winner".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "version two"));
            first.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String versionTwo = first.refs().get("refs/heads/main");

        List<RefUpdateResult> results = second.publishPack(
                update.pack(), update.refUpdates(), true, GitNativeRepositoryAccessHook.ALLOW_ALL);

        assertThat(results).extracting(RefUpdateResult::status)
                .containsExactly(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
        assertThatThrownBy(() -> second.requireSuccess(results))
                .isInstanceOfSatisfying(GitRefConflictException.class, conflict ->
                        assertThat(conflict.update()).isEqualTo(update.refUpdates().getFirst()));

        assertThat(second.refs().get("refs/heads/main")).isEqualTo(versionTwo);
        assertThat(
                        second.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("orion.xml").readBytes()))
                .isEqualTo("version two".getBytes(StandardCharsets.UTF_8));
        assertThat(
                        second.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("winner.txt").readBytes()))
                .isEqualTo("winner".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void conditionalFileSaveBuildsFromExpectedVersionAndPreservesItsOtherFiles() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        NativeGitRepository repository = new NativeGitRepository(
                "demo.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("orion.xml").write("version one".getBytes(StandardCharsets.UTF_8));
            fileAccess.entry("preserved.txt").write("preserved".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "version one"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String expectedVersion = repository.refs().get("refs/heads/main");

        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, "main", expectedVersion,
                "version two", VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("orion.xml").write("version two".getBytes(StandardCharsets.UTF_8));
            return null;
        });
        assertThat(repository.publishPack(
                update.pack(), update.refUpdates(), true, GitNativeRepositoryAccessHook.ALLOW_ALL))
                .extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.APPLIED);

        assertThat(repository.refs().get("refs/heads/main")).isNotEqualTo(expectedVersion);
        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("orion.xml").readBytes()))
                .isEqualTo("version two".getBytes(StandardCharsets.UTF_8));
        assertThat(
                        repository.ref("main").<byte[], Exception>read(
                                        opened -> opened.entry("preserved.txt").readBytes()))
                .isEqualTo("preserved".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void repositoryPublishesOnlyTheExplicitFirstBranch() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        NativeGitRepository repository = new NativeGitRepository(
                "demo.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());

        try (GitFileAccess fileAccess = repository.ref("master").openOrEmpty()) {
            assertThat(fileAccess.baseRevision()).isEqualTo(new VcRevision.Absent());
            fileAccess.entry("orion.xml").write("initial acl".getBytes(StandardCharsets.UTF_8));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initial acl"));
            repository.ref("master").update(fileAccess.baseRevision(), commit);
        }

        assertThat(repository.refs()).containsOnlyKeys("refs/heads/master");
    }

    private NativeGitRepository repository() {
        InMemoryStorage storage = new InMemoryStorage();
        return new NativeGitRepository(
                "demo.git",
                storage,
                new InMemoryIndex(new RefId("refs/heads/main")),
                testRuntime.events());
    }
}
