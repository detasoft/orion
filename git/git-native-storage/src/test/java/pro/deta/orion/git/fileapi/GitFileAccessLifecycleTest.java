package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.parser.v2.id.RefId;
import org.junit.jupiter.api.Test;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import org.junit.jupiter.params.ParameterizedTest;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.GitIndexApi;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.index.RefSelection;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitFileAccessLifecycleTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedDiagnosticReadPreservesThePublicationConflict(boolean revoked) throws Exception {
        Exception failure = revoked
                ? new IllegalStateException("Proxy binding is unavailable")
                : new IOException("index unavailable");
        List<RefUpdate> attempts = new ArrayList<>();
        GitIndexApi index = proxy(GitIndexApi.class, (ignored, method, args) -> {
            throw failure;
        });
        try (InMemoryStorage storage = new InMemoryStorage()) {
            NativeGitRepository repository = new NativeGitRepository("demo", storage, index, testRuntime.events()) {
                @Override
                public RefUpdateResult updateRef(RefUpdate update) {
                    attempts.add(update);
                    return new RefUpdateResult(update, RefUpdateResult.Status.EXPECTED_OLD_MISMATCH,
                            Optional.empty());
                }
            };
            assertThatThrownBy(() -> repository.ref("main").createAt(new VcRevision.Stored("1".repeat(40))))
                    .isInstanceOfSatisfying(GitRefConflictException.class, conflict -> {
                        assertThat(attempts).containsExactly(conflict.update());
                        assertThat(conflict.getMessage()).contains("actual=<unknown>");
                        assertThat(conflict.getSuppressed()).containsExactly(failure);
                    });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void commitsOnlyOnceAndRejectsDataAccessAfterClose(boolean edit) throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        GitFileTestSupport.initialize(repository, "main");
        GitFileAccess files = repository.ref("main").open();
        VcRevision original = files.baseRevision();
        try (files) {
            if (edit) files.entry("file").write(new byte[]{1});
            VcRevision.Stored result = files.commit(VcChangeDescription.EMPTY);
            assertThat(result.equals(original)).isEqualTo(!edit);
            assertThat(files.baseRevision()).isSameAs(original);
            assertThatThrownBy(() -> files.commit(VcChangeDescription.EMPTY))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("committed");
            assertThatThrownBy(() -> files.entry("other").write(new byte[]{2}))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("committed");
            assertThatThrownBy(() -> files.entry("file").delete())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("committed");
        }
        assertThatThrownBy(() -> files.root().exists()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> files.root().list()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> files.entry("file").readBytes()).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> files.entry("file").write(new byte[]{3})).isInstanceOf(IllegalStateException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {Integer.MAX_VALUE, Integer.MAX_VALUE + 1L})
    void reportsTreeIdAndDeclaredSizeWhenObjectReadFails(long size) throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId tree = repository.writeObject(GitObjectType.TREE, new byte[0]);
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                ("tree " + tree + "\n\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        GitIndexAccess delegate = repository.index().createAccess(Optional.of(PackId.create()));
        try {
            IndexedObject original = delegate.locations(tree).getFirst();
            GitIndexAccess index = proxy(GitIndexAccess.class, (ignored, method, args) -> {
                if (method.getName().equals("locations") && tree.equals(args[0])) {
                    return List.of(new IndexedObject(original.packId(), tree, GitObjectType.TREE,
                            size, original.packOffset(), original.compressedSize(),
                            Optional.empty()));
                }
                return invoke(delegate, method, args);
            });
            NativeGitRepository observed = new NativeGitRepository("demo", repository.storage(),
                    observing(repository.index(), index), testRuntime.events());
            assertThatThrownBy(() -> observed.openFiles(new VcRevision.Stored(commit.toHex())))
                    .isInstanceOf(IllegalStateException.class)
                    .cause().isInstanceOf(GitOperationException.class)
                    .hasMessageContaining(Long.toString(size)).hasMessageContaining(tree.toHex());
        } finally {
            delegate.discard();
        }
    }

    private static GitIndexApi observing(GitIndexApi owner, GitIndexAccess access) {
        return proxy(GitIndexApi.class, (ignored, method, args) ->
                method.getName().equals("createAccess") ? access : invoke(owner, method, args));
    }

    private record Range(PackId pack, long offset, long length) {}

    private static Range range(NativeGitRepository repository, ObjectId id) throws IOException {
        IndexedObject object = repository.index().withAccess(index -> index.locations(id).getFirst());
        assertThat(object.delta()).isEmpty();
        return new Range(object.packId(), object.packOffset(), object.compressedSize());
    }

    @Test
    void readsEachOriginalDirectoryOncePerOperation() throws Exception {
        List<Range> reads = new ArrayList<>();
        NativeGitRepositoryProvider provider = new NativeGitRepositoryProvider(
                NativeGitRepositoryBackend.inMemory(testRuntime.events())) {
            @Override
            public Result<NativeGitRepository> openForWrite(String name) {
                NativeGitRepository source = retained(name);
                GitStorageApi storage = proxy(GitStorageApi.class, (ignored, method, args) -> {
                    Object delegate = invoke(source.storage(), method, args);
                    if (!method.getName().equals("createAccess")) return delegate;
                    return proxy(GitStorageAccess.class, (access, call, values) -> {
                        if (call.getName().equals("readPack")) {
                            reads.add(new Range((PackId) values[0], (long) values[1], (long) values[2]));
                        }
                        return invoke(delegate, call, values);
                    });
                });
                return new Result.Success<>(new NativeGitRepository(name, storage, source.index(), source.events()));
            }
        };
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        String path = "docs/api/file.md";
        GitFile file = new GitFile(provider, repository.ref("main"), path);
        GitFileTestSupport.initialize(repository, "main");
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.ref("main").open()) {
            files.entry(path).write(FileMode.EXECUTABLE_FILE, new byte[]{1});
            files.entry("docs/api/other").write(new byte[]{2});
            commit = files.commit(VcChangeDescription.EMPTY);
            repository.ref("main").update(files.baseRevision(), commit);
        }
        Range docs;
        Range api;
        try (GitFileAccess files = repository.openFiles(commit)) {
            docs = range(repository, files.root().list().getFirst().objectId());
            api = range(repository, files.entry("docs").list().getFirst().objectId());
        }
        CommitId updated = file.write(new CommitId(commit.value()), new byte[]{3}, VcChangeDescription.EMPTY);
        assertThat(reads).filteredOn(range -> range.equals(docs) || range.equals(api))
                .containsExactly(docs, api);
        assertThat(file.read(updated)).containsExactly(3);
        try (GitFileAccess files = repository.ref("main").open()) {
            assertThat(files.entry("docs/api").list().getFirst().mode()).isEqualTo(FileMode.EXECUTABLE_FILE);
        }
        reads.clear();
        NativeGitRepository observed = provider.openForWrite("demo").valueOrFailure("repository");
        try (GitFileAccess files = observed.openFiles(commit)) {
            assertThat(files.entry("docs/api").list()).hasSize(2);
            assertThat(files.entry(path).readBytes()).containsExactly(1);
            assertThat(files.entry("docs/api/other").readBytes()).containsExactly(2);
        }
        assertThat(reads).filteredOn(range -> range.equals(docs) || range.equals(api))
                .containsExactly(docs, api);
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void discardsStorageBeforeIndexAndPreservesCleanupFailures(boolean failPack, boolean failIndex) throws Exception {
        List<String> calls = new ArrayList<>();
        IOException packFailure = new IOException("pack close failed");
        IOException indexFailure = new IOException("index discard failed");
        try (InMemoryStorage storage = new InMemoryStorage(); InMemoryIndex owner = new InMemoryIndex(new RefId("refs/heads/main"))) {
            NativeGitRepository seed = new NativeGitRepository("demo", storage, owner, testRuntime.events());
            pro.deta.orion.git.parser.v2.id.ObjectId tree = seed.writeObject(
                    pro.deta.orion.git.parser.v2.data.GitObjectType.TREE, new byte[0]);
            pro.deta.orion.git.parser.v2.id.ObjectId commit = seed.writeObject(
                    pro.deta.orion.git.parser.v2.data.GitObjectType.COMMIT,
                    ("tree " + tree.toHex() + "\nauthor Test <test@example.invalid> 1 +0000\n"
                            + "committer Test <test@example.invalid> 1 +0000\n\nseed\n")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            GitIndexAccess delegate = owner.createAccess(Optional.of(PackId.create()));
            GitIndexAccess index = proxy(GitIndexAccess.class, (ignored, method, args) -> {
                if (method.getName().equals("discard")) {
                    calls.add("index");
                    delegate.discard();
                    if (failIndex) throw indexFailure;
                    return null;
                }
                return invoke(delegate, method, args);
            });
            GitStorageApi observed = proxy(GitStorageApi.class, (ignored, method, args) -> {
                Object result = invoke(storage, method, args);
                if (!method.getName().equals("createAccess")) return result;
                GitStorageAccess delegateStorage = (GitStorageAccess) result;
                return proxy(GitStorageAccess.class, (accessProxy, accessMethod, accessArgs) -> {
                    if (accessMethod.getName().equals("discard")) {
                        calls.add("storage");
                        assertThat(delegate.snapshotRefs(new RefSelection.All()).refs()).isEmpty();
                        delegateStorage.discard();
                        if (failPack) throw packFailure;
                        return null;
                    }
                    return invoke(delegateStorage, accessMethod, accessArgs);
                });
            });
            NativeGitRepository repository = new NativeGitRepository("demo", observed,
                    observing(owner, index), testRuntime.events());
            GitFileAccess access = repository.openFiles(new VcRevision.Stored(commit.toHex()));
            try {
                if (failPack || failIndex) {
                    IOException expected = failPack ? packFailure : indexFailure;
                    assertThatThrownBy(access::close).isInstanceOf(java.io.UncheckedIOException.class)
                            .hasCause(expected);
                    assertThat(expected.getSuppressed()).containsExactly(
                            failPack && failIndex ? new Throwable[]{indexFailure} : new Throwable[0]);
                } else {
                    access.close();
                }
                assertThat(calls).containsExactly("storage", "index");
                assertThatThrownBy(() -> delegate.snapshotRefs(new RefSelection.All())).isInstanceOf(IOException.class);
            } finally {
                delegate.discard();
            }
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
