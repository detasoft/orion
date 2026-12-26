package pro.deta.orion.git.nativestorage;


import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.fileapi.GitEntry;
import static pro.deta.orion.git.fileapi.GitFileTestSupport.initialize;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;

import pro.deta.orion.net.io.BufferedByteInputV2;

import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.zip.DeflaterOutputStream;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitFileAccessTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path directory;

    @Test
    void deletingMissingChildrenPreservesAStoredEmptyTree() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId empty = repository.writeObject(GitObjectType.TREE, new byte[0]);
        ObjectId root = repository.writeObject(GitObjectType.TREE, tree("40000 empty", empty));
        ObjectId initial = repository.writeObject(GitObjectType.COMMIT,
                ("tree " + root + "\n\n").getBytes(StandardCharsets.US_ASCII));
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Stored(initial.toHex()))) {
            GitEntry directory = files.entry("empty");
            assertThat(directory.objectId()).isEqualTo(empty);
            directory.child("missing").delete();
            assertThat(directory.objectId()).isEqualTo(empty);
            assertThat(files.root().list()).containsExactly(directory);
            assertThat(files.root().objectId()).isEqualTo(root);
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.openFiles(commit)) {
            assertThat(files.entry("empty").objectId()).isEqualTo(empty);
            assertThat(files.entry("empty").list()).isEmpty();
        }
    }

    @Test
    void malformedNamesCannotOverwriteALiteralQuestionMark() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        String pair = Character.toString(0x1F680);
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            GitEntry root = files.root();
            root.child("?").write(new byte[]{1});
            for (char unpaired : new char[]{0xD800, 0xDC00}) {
                assertThatThrownBy(() -> root.child(String.valueOf(unpaired)))
                        .isInstanceOf(IllegalArgumentException.class);
            }
            root.child(pair).write(new byte[]{2});
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.openFiles(commit)) {
            assertThat(files.entry("?").readBytes()).containsExactly(1);
            assertThat(files.entry(pair).readBytes()).containsExactly(2);
            assertThat(files.root().list()).extracting(GitEntry::name).containsExactly("?", pair);
        }
    }

    @Test
    void rootAndLiveAddressesFollowOnlyTheirOperation() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        GitEntry listed;
        ObjectId empty;
        ObjectId preview;
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            GitEntry root = files.root();
            assertThat(root.isRoot()).isTrue();
            assertThat(root.parent()).isEmpty();
            assertThat(root).isEqualTo(files.entry(""));
            assertThat(root.exists()).isTrue();
            assertThat(root.isDirectory()).isTrue();
            empty = root.objectId();
            for (String invalid : List.of("", ".", "..", "a/b", "a\0b")) {
                assertThatThrownBy(() -> root.child(invalid)).isInstanceOf(IllegalArgumentException.class);
            }
            GitEntry api = files.entry("docs/api");
            assertThat(api).isEqualTo(root.child("docs").child("api"));
            GitEntry readme = api.child("README.md");
            assertThat(readme.parent()).contains(api);
            assertThat(readme.exists()).isFalse();
            assertThatThrownBy(readme::mode).isInstanceOf(GitRepositoryFileNotFoundException.class);
            assertThatThrownBy(readme::objectId).isInstanceOf(GitRepositoryFileNotFoundException.class);
            readme.write(new byte[]{1});
            List<GitEntry> children = api.list();
            listed = children.getFirst();
            ObjectId first = listed.objectId();
            files.entry("docs/api/README.md").write(new byte[]{2});
            api.child("example.md").write(new byte[]{3});
            assertThat(children).containsExactly(readme);
            assertThat(listed.objectId()).isNotEqualTo(first);
            assertThat(listed.readBytes()).containsExactly(2);
            assertThat(listed.isFile()).isTrue();
            assertThat(listed.isExecutable()).isFalse();
            preview = root.objectId();
            assertThatThrownBy(root::delete).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> root.write(new byte[0])).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> root.write(FileMode.REGULAR_FILE, new byte[0]))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> root.write(FileMode.REGULAR_FILE, 1, input(1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(root.objectId()).isEqualTo(preview);
            assertThat(root.list()).containsExactly(files.entry("docs"));
            readme.write(readme.readBytes());
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        assertThat(listed.path()).isEqualTo("docs/api/README.md");
        assertThat(listed.name()).isEqualTo("README.md");
        assertThatThrownBy(listed::exists).isInstanceOf(IllegalStateException.class);
        assertThat(repository.readObject(empty)).isEmpty();
        try (GitFileAccess files = repository.openFiles(commit)) {
            assertThat(files.root().objectId()).isEqualTo(preview);
            GitEntry api = files.entry("docs/api");
            GitEntry old = api.list().getFirst();
            for (GitEntry child : api.list()) child.delete();
            assertThat(api.exists()).isFalse();
            api.write(new byte[]{4});
            assertThat(api.isFile()).isTrue();
            assertThat(old.exists()).isFalse();
            assertThatThrownBy(old::readBytes).isInstanceOf(GitRepositoryFileNotFoundException.class);
        }
    }

    @Test
    void editsAreLocalToEachAddressOfASharedSubtree() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            files.entry("left/file").write(new byte[]{1});
            files.entry("right/file").write(new byte[]{1});
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        ObjectId shared;
        ObjectId left;
        try (GitFileAccess files = repository.openFiles(commit)) {
            shared = files.entry("right").objectId();
            assertThat(files.entry("left").objectId()).isEqualTo(shared);
            GitEntry entry = files.entry("left/file");
            entry.delete();
            entry.child("child").write(new byte[]{2});
            assertThat(entry.isDirectory()).isTrue();
            assertThat(entry.list()).containsExactly(entry.child("child"));
            assertThat(files.entry("right/file").readBytes()).containsExactly(1);
            left = files.entry("left").objectId();
            assertThat(left).isNotEqualTo(shared);
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.openFiles(commit)) {
            assertThat(files.entry("right").objectId()).isEqualTo(shared);
            assertThat(files.entry("left").objectId()).isEqualTo(left);
            assertThat(files.entry("right/file").readBytes()).containsExactly(1);
            assertThat(files.entry("left/file/child").readBytes()).containsExactly(2);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "nested", "slash", ".", ".."})
    void rejectsAmbiguousRawNamesWithoutMovingTheBranch(String scenario) throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId blob = repository.writeObject(GitObjectType.BLOB, new byte[]{1});
        ObjectId child = repository.writeObject(GitObjectType.TREE, tree("100644 b", blob));
        String name = switch (scenario) {
            case ".", ".." -> scenario;
            case "slash" -> "a/b";
            default -> "a";
        };
        boolean nested = scenario.equals("nested");
        ObjectId malformed = repository.writeObject(GitObjectType.TREE,
                tree("40000 a", child, tree("100644 " + name, blob)));
        ObjectId root = nested ? repository.writeObject(GitObjectType.TREE, tree("40000 docs", malformed))
                : malformed;
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                ("tree " + root + "\n\n").getBytes(StandardCharsets.US_ASCII));
        repository.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), commit.toHex()));
        if (nested) {
            try (GitFileAccess files = repository.ref("main").open()) {
                assertThatThrownBy(() -> files.entry("docs/new").write(new byte[]{2}))
                        .isInstanceOf(GitOperationException.class)
                        .hasMessageContaining("Duplicate").hasMessageContaining(malformed.toHex());
                files.entry("docs/new").write(FileMode.REGULAR_FILE, new byte[]{2});
                assertThatThrownBy(() -> files.commit(VcChangeDescription.EMPTY))
                        .isInstanceOf(GitOperationException.class)
                        .hasMessageContaining("Duplicate").hasMessageContaining(malformed.toHex());
            }
        } else {
            assertThatThrownBy(() -> repository.ref("main").open())
                    .cause().isInstanceOf(GitOperationException.class)
                    .hasMessageContaining(name.equals("a") ? "Duplicate" : "Invalid")
                    .hasMessageContaining(malformed.toHex());
        }
        assertThat(repository.refs()).containsEntry("refs/heads/main", commit.toHex());
    }

    @Test
    void permitsDotPrefixedNames() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            files.entry(".gitignore").write(new byte[]{1});
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.openFiles(commit)) {
            assertThat(files.entry(".gitignore").readBytes()).containsExactly(1);
        }
    }

    @Test
    void readsNestedTreeFromRefDelta() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId blob = repository.writeObject(GitObjectType.BLOB, new byte[]{1});
        ObjectId base = repository.writeObject(GitObjectType.TREE, new byte[0]);
        byte[] target = tree("100644 b", blob);
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressed)) {
            deflater.write(new byte[]{0, (byte) target.length, (byte) target.length});
            deflater.write(target);
        }
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        try (PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(pack), 1);
             BufferedByteInputV2 delta = new BufferedByteInputV2(new ByteArrayInputStream(compressed.toByteArray()))) {
            writer.writeCompressed(GitObjectType.REF_DELTA, target.length + 3, Optional.of(base), delta);
            writer.finish();
        }
        ObjectId child;
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(pack.toByteArray()))) {
            PackId id = repository.ingestAndPublish(input).packId();
            child = repository.index().withAccess(access -> access.objects(id).getFirst().objectId());
        }
        ObjectId root = repository.writeObject(GitObjectType.TREE, tree("40000 a", child));
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                ("tree " + root + "\n\n").getBytes(StandardCharsets.US_ASCII));
        try (GitFileAccess files = repository.openFiles(new VcRevision.Stored(commit.toHex()))) {
            assertThat(files.entry("a/b").readBytes()).containsExactly(1);
        }
    }

    private static byte[] tree(String name, ObjectId id, byte[]... rest) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        data.writeBytes((name + "\0").getBytes(StandardCharsets.US_ASCII));
        data.writeBytes(id.toBytes());
        for (byte[] entry : rest) data.writeBytes(entry);
        return data.toByteArray();
    }

    @Test
    void existsTracksFilesAndDirectoriesAcrossPendingChanges() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        VcRevision.Stored commit;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            assertThat(files.root().exists()).isTrue();
            assertThat(files.entry("docs").exists()).isFalse();
            files.entry("docs/sub/café").write(new byte[] {1});
            assertThat(files.entry("docs/sub").exists()).isTrue();
            assertThat(files.entry("docs/sub/café").exists()).isTrue();
            assertThat(files.entry("doc").exists()).isFalse();
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.openFiles(commit)) {
            assertThat(files.entry("docs").exists()).isTrue();
            assertThat(files.entry("docs/sub/café").exists()).isTrue();
            assertThat(files.entry("docs/sub/café/child").exists()).isFalse();
            files.entry("docs/sub/café").delete();
            assertThat(files.entry("docs/sub/café").exists()).isFalse();
            assertThat(files.entry("docs").exists()).isFalse();
            files.entry("docs/new").write(new byte[] {2});
            assertThat(files.entry("docs").exists()).isTrue();
            assertThat(files.entry("docs/sub").exists()).isFalse();
            assertThatThrownBy(() -> files.entry("../docs").exists()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void existsPropagatesMissingTreeObject() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        byte[] entry = "40000 docs\0".getBytes(StandardCharsets.US_ASCII);
        ObjectId root = repository.writeObject(GitObjectType.TREE, Arrays.copyOf(entry, entry.length + 20));
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT,
                ("tree " + root.toHex() + "\n\n").getBytes(StandardCharsets.US_ASCII));
        try (GitFileAccess files = repository.openFiles(new VcRevision.Stored(commit.toHex()))) {
            assertThatThrownBy(() -> files.entry("docs/file").exists())
                    .isInstanceOf(IOException.class).hasMessageContaining("Object not found");
        }
    }

    @Test
    void listingDoesNotStoreIntermediateTrees() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId intermediate;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            files.entry("docs/file").write(new byte[] {1});
            intermediate = files.root().list().getFirst().objectId();
            files.entry("docs/file").write(new byte[] {2});
            files.commit(VcChangeDescription.EMPTY);
        }
        assertThat(repository.readObject(intermediate)).isEmpty();
    }

    @Test
    void listsImmediateChildrenBeforeAndAfterCommit() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        VcRevision.Stored commit;
        List<GitEntry> root;
        ObjectId docsId;
        ObjectId textId;
        try (GitFileAccess files = repository.openFiles(new VcRevision.Absent())) {
            assertThat(files.root().list()).isEmpty();
            files.entry("docs/café.md").write(new byte[] {1});
            files.entry("docs.txt").write(new byte[] {2});
            root = files.root().list();
            assertThat(root).extracting(GitEntry::name).containsExactly("docs.txt", "docs");
            docsId = root.getLast().objectId();
            textId = root.getFirst().objectId();
            assertThat(root.getFirst().mode()).isEqualTo(FileMode.REGULAR_FILE);
            assertThat(root.getLast().mode()).isEqualTo(FileMode.TREE);
            assertThat(files.entry("docs").list()).extracting(GitEntry::name).containsExactly("café.md");
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.openFiles(commit)) {
            List<GitEntry> reopened = files.root().list();
            assertThat(reopened).extracting(GitEntry::name).containsExactly("docs.txt", "docs");
            assertThat(reopened.getFirst().mode()).isEqualTo(FileMode.REGULAR_FILE);
            assertThat(reopened.getLast().mode()).isEqualTo(FileMode.TREE);
            assertThat(reopened.getFirst().objectId()).isEqualTo(textId);
            assertThat(reopened.getLast().objectId()).isEqualTo(docsId);
            assertThat(reopened.getFirst()).isNotEqualTo(root.getFirst());
            GitEntry child = files.entry("docs").list().getFirst();
            assertThat(child.name()).isEqualTo("café.md");
            assertThat(child.objectId()).isEqualTo(files.entry("docs/café.md").objectId());
            files.entry("docs/café.md").delete();
            assertThat(files.root().list()).containsExactly(reopened.getFirst());
            assertThatThrownBy(() -> files.entry("docs").list()).isInstanceOf(GitRepositoryFileNotFoundException.class);
            files.entry("docs/new").write(new byte[] {3});
            assertThat(files.entry("docs").list()).extracting(GitEntry::name).containsExactly("new");
            assertThatThrownBy(() -> files.entry("docs.txt").list()).isInstanceOf(GitOperationException.class)
                    .hasMessageContaining("not a directory");
            assertThatThrownBy(() -> files.entry("../docs").list()).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void pinsTheSelectedBranchUntilTheOperationCloses() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        GitRef topic = repository.ref("topic");
        VcRevision.Stored first;
        try (GitFileAccess files = topic.openOrEmpty()) {
            files.entry("file").write(new byte[] {1});
            first = files.commit(VcChangeDescription.EMPTY);
            topic.update(files.baseRevision(), first);
            assertThat(first.ref()).isEmpty();
        }
        try (GitFileAccess snapshot = topic.open()) {
            try (GitFileAccess writer = topic.open()) {
                writer.entry("file").write(new byte[] {2});
                VcRevision.Stored commit = writer.commit(VcChangeDescription.EMPTY);
                topic.update(writer.baseRevision(), commit);
            }
            VcRevision.Stored pinned = (VcRevision.Stored) snapshot.baseRevision();
            assertThat(pinned.ref()).contains(topic.id());
            assertThat(pinned).isEqualTo(first);
            assertThat(snapshot.entry("file").readBytes()).containsExactly(1);
            byte[] original = repository.readFiles(pinned, files -> {
                assertThat(files.baseRevision().ref()).contains(topic.id());
                return files.entry("file").readBytes();
            });
            assertThat(original).containsExactly(1);
            byte[] updated = topic.read(files -> files.entry("file").readBytes());
            assertThat(updated).containsExactly(2);
        }
    }

    @Test
    void rejectsRefUpdatesForDetachedCommits() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        initialize(repository, "main");
        String head = repository.refs().get("refs/heads/main");
        for (VcRevision.ReadTarget target : List.of(
                new VcRevision.Absent(), new VcRevision.Stored(head), new VcRevision.Latest())) {
            try (GitFileAccess files = repository.openFiles(target)) {
                assertThat(files.baseRevision().ref()).isEmpty();
                if (target instanceof VcRevision.Absent) {
                    assertThat(files.root().list()).isEmpty();
                    assertThat(files.baseRevision()).isInstanceOf(VcRevision.Absent.class);
                } else {
                    assertThat(files.baseRevision()).isEqualTo(new VcRevision.Stored(head));
                }
                files.entry("file").write(new byte[] {1});
                VcRevision.Stored commit = files.commit(VcChangeDescription.EMPTY);
                assertThatThrownBy(() -> repository.ref("main").update(files.baseRevision(), commit))
                        .isInstanceOf(IllegalArgumentException.class).hasMessage("Missing source ref");
            }
        }
        assertThat(repository.refs()).containsOnlyKeys("refs/heads/main")
                .containsEntry("refs/heads/main", head);
    }

    @Test
    void writesDifferentMessagesWithTheSameAuthor() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("metadata").valueOrFailure("repository");
        VcChangeAuthor author = new VcChangeAuthor("Ирина", "irina@example.test");
        for (String message : List.of("first commit", "обновление\nвторая строка")) {
            initialize(repository, "main");
            String revision;
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("file").write(message.getBytes(StandardCharsets.UTF_8));
                VcRevision.Stored created = access.commit(new VcChangeDescription(author, message));
                repository.ref("main").update(access.baseRevision(), created);
                revision = created.value();
            }
            String commit = new String(repository.readObject(new ObjectId(revision)).orElseThrow().data(),
                    StandardCharsets.UTF_8);
            assertThat(commit).contains("author Ирина <irina@example.test> 0 +0000\n",
                    "committer Ирина <irina@example.test> 0 +0000\n");
            assertThat(commit).endsWith("\n\n" + message + "\n");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \t"})
    void preservesDefaultCommitIdentityAndMessage(String message) throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("metadata").valueOrFailure("repository");
        initialize(repository, "main");
        String revision;
        try (GitFileAccess access = repository.ref("main").open()) {
            access.entry("file").write(new byte[] {1});
            VcRevision.Stored created = access.commit(new VcChangeDescription(null, message));
            repository.ref("main").update(access.baseRevision(), created);
            revision = created.value();
        }
        String commit = new String(repository.readObject(new ObjectId(revision)).orElseThrow().data(),
                StandardCharsets.UTF_8);
        assertThat(commit).contains("author orion <orion@localhost> 0 +0000\n",
                "committer orion <orion@localhost> 0 +0000\n");
        assertThat(commit).endsWith("\n\nupdate files\n");
    }

    @Test
    void publishesOnlyTheSelectedBranchAndPreservesSymbolicOrDetachedHead() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            repository.index().withAccess(index -> {
                index.updateHead(new Head.Symbolic(new RefId("refs/heads/trunk")));
                index.apply();
                return null;
            });
            assertThat(repository.index().getHEAD())
                    .isEqualTo(new Head.Symbolic(new RefId("refs/heads/trunk")));
            try (GitFileAccess access = repository.ref("topic").openOrEmpty()) {
                access.entry("file").write(new byte[] {1});
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
                repository.ref("topic").update(access.baseRevision(), commit);
            }

            assertThat(repository.refs()).containsOnlyKeys("refs/heads/topic");
            assertThat(repository.index().getHEAD()).isEqualTo(new Head.Symbolic(new RefId("refs/heads/trunk")));

            CommitId detached = new CommitId(new ObjectId(repository.refs().get("refs/heads/topic")).toBytes());
            repository.index().withAccess(index -> {
                index.updateHead(new Head.Detached(detached));
                index.apply();
                return null;
            });
            assertThat(repository.index().getHEAD()).isEqualTo(new Head.Detached(detached));
            try (GitFileAccess access = repository.ref("other").openOrEmpty()) {
                access.entry("file").write(new byte[] {2});
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "second"));
                repository.ref("other").update(access.baseRevision(), commit);
            }

            assertThat(repository.refs()).containsOnlyKeys("refs/heads/topic", "refs/heads/other");
            assertThat(repository.index().getHEAD()).isEqualTo(new Head.Detached(detached));
        }
    }

    @Test
    void streamsOneFileAndReusesUntouchedTrees() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess fileAccess = repository.ref("main").open()) {
                fileAccess.entry("nested/keep").write(new byte[] {7});
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "initial"));
                repository.ref("main").update(fileAccess.baseRevision(), commit);
            }

            initialize(repository, "main");
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 3, input(1, 2, 3));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "config"));
                repository.ref("main").update(access.baseRevision(), commit);
            }

            assertThat(
                            repository.ref("main").<byte[], Exception>read(
                                            file -> file.entry("nested/keep").readBytes()))
                    .isEqualTo(new byte[] {7});
            assertThat(
                            repository.ref("main").<byte[], Exception>read(
                                            file -> file.entry("orion.xml").readBytes()))
                    .isEqualTo(new byte[] {1, 2, 3});
        }
    }

    @Test
    void discardsWhenCallbackFailsAndLeavesBorrowedInputOpen() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            InputStream input = new ByteArrayInputStream(new byte[]{1}) {
                @Override
                public void close() {
                    throw new AssertionError("Borrowed input must not be closed");
                }
            };
            initialize(repository, "main");
            String base = repository.refs().get("refs/heads/main");
            int packs = repository.index().withAccess(index -> index.packs().size());
            IOException failure = new IOException("callback failed");
            assertThatThrownBy(() -> repository.ref("main").read(access -> {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 1, new BufferedByteInputV2(input));
                throw failure;
            })).isSameAs(failure);
            assertThat(repository.refs()).containsOnlyKeys("refs/heads/main").containsEntry("refs/heads/main", base);
            repository.index().withAccess(index -> {
                assertThat(index.packs()).hasSize(packs);
                return null;
            });
        }
    }

    @Test
    void rejectsConcurrentUpdateAtRefPublication() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 1, input(1));
                VcRevision.Stored winner;
                try (GitFileAccess fileAccess = repository.ref("main").open()) {
                    fileAccess.entry("orion.xml").write(new byte[] {2});
                    winner = fileAccess.commit(
                            new VcChangeDescription(VcChangeAuthor.EMPTY, "winner"));
                    repository.ref("main").update(fileAccess.baseRevision(), winner);
                }

                VcRevision.Stored commit = access.commit(VcChangeDescription.EMPTY);
                assertThat(repository.readObject(new ObjectId(commit.value()))).isPresent();
                assertThat(repository.readObject(new ObjectId(winner.value()))).isPresent();
                assertThatThrownBy(() -> repository.ref("main").update(access.baseRevision(), commit))
                        .isInstanceOfSatisfying(GitRefConflictException.class, conflict -> {
                            assertThat(conflict.actual()).contains(new ObjectId(winner.value()));
                            assertThat(conflict.update().newId().orElseThrow())
                                    .isNotEqualTo(new ObjectId(winner.value()));
                        });
            }

            assertThat(
                            repository.ref("main").<byte[], Exception>read(
                                            file -> file.entry("orion.xml").readBytes()))
                    .isEqualTo(new byte[] {2});
        }
    }

    @Test
    void rejectsTruncatedInputWithoutPublishing() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            String base = repository.refs().get("refs/heads/main");
            try (GitFileAccess access = repository.ref("main").open();
                 BufferedByteInputV2 truncated = input(1)) {
                assertThatThrownBy(() -> access.entry("orion.xml").write(FileMode.REGULAR_FILE, 2, truncated))
                        .isInstanceOf(EOFException.class);
            }
            assertThat(repository.refs()).containsEntry("refs/heads/main", base);
        }
    }

    @Test
    void consumesTemporaryFileDuringWriteAndDeduplicatesItsBlob() throws Exception {
        Path source = directory.resolve("temporary-content");
        byte[] block = new byte[8192];
        Arrays.fill(block, (byte) 37);
        try (OutputStream output = Files.newOutputStream(source)) {
            for (int count = 0; count < 512; count++) {
                output.write(block);
            }
        }
        try (NativeGitRepository repository =
                NativeGitRepositoryProvider.file(
                                directory.resolve("repositories"), testRuntime.events())
                        .create("demo")
                        .valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess access = repository.ref("main").open()) {
                for (String name : List.of("first", "second")) {
                    try (BufferedByteInputV2 input =
                            new BufferedByteInputV2(Files.newInputStream(source))) {
                        access.entry(name).write(FileMode.REGULAR_FILE, Files.size(source), input);
                        assertThat(input.buffer()).isNull();
                    }
                }
                Files.delete(source);
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "stream"));
                repository.ref("main").update(access.baseRevision(), commit);
            }

            byte[] content =
                    repository.ref("main").read(
                                    file -> file.entry("second").readBytes());
            assertThat(content).hasSize(8192 * 512).containsOnly((byte) 37);
        }
    }

    @Test
    void rejectsExplicitCreationWhenTheBranchAlreadyExists() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 1, input(1));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "winner"));
                repository.ref("main").update(access.baseRevision(), commit);
            }

            String winner = repository.refs().get("refs/heads/main");
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 1, input(2));
                VcRevision.Stored created = access.commit(VcChangeDescription.EMPTY);
                assertThatThrownBy(() -> repository.ref("main").createAt(created))
                        .isInstanceOf(GitRefConflictException.class);
            }
            assertThat(repository.refs().get("refs/heads/main")).isEqualTo(winner);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"main", "configuration"})
    void createsAnExplicitlyAbsentBranch(String branch) throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "base");
            VcRevision.Stored created;
            try (GitFileAccess access = repository.ref("base").open()) {
                access.entry("material.p12").write(FileMode.REGULAR_FILE, 1, input(1));
                created = access.commit(VcChangeDescription.EMPTY);
                repository.ref(branch).createAt(created);
            }
            assertThat(repository.refs()).containsEntry("refs/heads/" + branch, created.value());
            byte[] bytes = repository.readFiles(created, access -> access.entry("material.p12").read(
                    (type, size, base, input) -> input.readBytes(Math.toIntExact(size))));
            assertThat(bytes).containsExactly(1);
        }
    }

    @Test
    void streamsTheRequestedRevisionAfterTheBranchMoves() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 3, input(1, 2, 3));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
                repository.ref("main").update(access.baseRevision(), commit);
            }

            ObjectId first = new ObjectId(repository.refs().get("refs/heads/main"));
            initialize(repository, "main");
            try (GitFileAccess access = repository.ref("main").open()) {
                access.entry("orion.xml").write(FileMode.REGULAR_FILE, 1, input(4));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "second"));
                repository.ref("main").update(access.baseRevision(), commit);
            }

            byte[] previous = repository.readFiles(new VcRevision.Stored(first.toHex()),
                    access -> access.entry("orion.xml").read(
                            (type, size, base, input) -> input.readBytes(Math.toIntExact(size))));
            assertThat(previous).containsExactly(1, 2, 3);
            ObjectId current = new ObjectId(repository.refs().get("refs/heads/main"));
            byte[] latest = repository.readFiles(new VcRevision.Stored(current.toHex()),
                    access -> access.entry("orion.xml").read(
                            (type, size, base, input) -> input.readBytes(Math.toIntExact(size))));
            assertThat(latest).containsExactly(4);
            IOException failure = new IOException("reader failed");
            assertThatThrownBy(
                            () ->
                                    repository
                                            .readFiles(
                                                    new VcRevision.Stored(current.toHex()),
                                                    access ->
                                                            access.entry("orion.xml").read(
                                                                    (type, size, base, input) -> {
                                                                        throw failure;
                                                                    })))
                    .isSameAs(failure);
            assertThat(repository.refs().get("refs/heads/main")).isEqualTo(current.toHex());
        }
    }

    @Test
    void returnsCallbackResultWithoutApplyingImplicitly() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            String base = repository.refs().get("refs/heads/main");
            String result = repository.ref("main").read(access -> {
                try (BufferedByteInputV2 input = input(1)) {
                    access.entry("orion.xml").write(FileMode.REGULAR_FILE, 1, input);
                }
                return "result";
            });
            assertThat(result).isEqualTo("result");
            assertThat(repository.refs()).containsEntry("refs/heads/main", base);
            assertThatThrownBy(() -> repository.ref("main").read(
                    access -> access.entry("orion.xml").readBytes())).isInstanceOf(GitRepositoryFileNotFoundException.class);
        }
    }

    private static BufferedByteInputV2 input(int... content) {
        byte[] bytes = new byte[content.length];
        for (int index = 0; index < content.length; index++) {
            bytes[index] = (byte) content[index];
        }
        return new BufferedByteInputV2(new ByteArrayInputStream(bytes));
    }
}
