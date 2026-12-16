package pro.deta.orion.git.nativestorage;


import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.fileapi.TreeEntry;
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
            try (GitFileAccess files = repository.files().open(repository.ref("main"))) {
                files.write("docs/new", FileMode.REGULAR_FILE, new byte[]{2});
                assertThatThrownBy(() -> files.commit(VcChangeDescription.EMPTY))
                        .isInstanceOf(GitOperationException.class)
                        .hasMessageContaining("Duplicate").hasMessageContaining(malformed.toHex());
            }
        } else {
            assertThatThrownBy(() -> repository.files().open(repository.ref("main")))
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
        try (GitFileAccess files = repository.files().open(new VcRevision.Absent())) {
            files.write(".gitignore", new byte[]{1});
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.files().open(commit)) {
            assertThat(files.readBytes(".gitignore")).containsExactly(1);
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
        try (GitFileAccess files = repository.files().open(new VcRevision.Stored(commit.toHex()))) {
            assertThat(files.readBytes("a/b")).containsExactly(1);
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
        try (GitFileAccess files = repository.files().open(new VcRevision.Absent())) {
            assertThat(files.exists("")).isTrue();
            assertThat(files.exists("docs")).isFalse();
            files.write("docs/sub/café", new byte[] {1});
            assertThat(files.exists("docs/sub")).isTrue();
            assertThat(files.exists("docs/sub/café")).isTrue();
            assertThat(files.exists("doc")).isFalse();
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.files().open(commit)) {
            assertThat(files.exists("docs")).isTrue();
            assertThat(files.exists("docs/sub/café")).isTrue();
            assertThat(files.exists("docs/sub/café/child")).isFalse();
            files.delete("docs/sub/café");
            assertThat(files.exists("docs/sub/café")).isFalse();
            assertThat(files.exists("docs")).isFalse();
            files.write("docs/new", new byte[] {2});
            assertThat(files.exists("docs")).isTrue();
            assertThat(files.exists("docs/sub")).isFalse();
            assertThatThrownBy(() -> files.exists("../docs")).isInstanceOf(IllegalArgumentException.class);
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
        try (GitFileAccess files = repository.files().open(new VcRevision.Stored(commit.toHex()))) {
            assertThatThrownBy(() -> files.exists("docs/file"))
                    .isInstanceOf(IOException.class).hasMessageContaining("Object not found");
        }
    }

    @Test
    void listingDoesNotStoreIntermediateTrees() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId intermediate;
        try (GitFileAccess files = repository.files().open(new VcRevision.Absent())) {
            files.write("docs/file", new byte[] {1});
            intermediate = files.list("").getFirst().objectId();
            files.write("docs/file", new byte[] {2});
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
        List<TreeEntry> root;
        try (GitFileAccess files = repository.files().open(new VcRevision.Absent())) {
            assertThat(files.list("")).isEmpty();
            files.write("docs/café.md", new byte[] {1});
            files.write("docs.txt", new byte[] {2});
            root = files.list("");
            assertThat(root).extracting(TreeEntry::name).containsExactly("docs.txt", "docs");
            assertThat(root).extracting(TreeEntry::mode).containsExactly(FileMode.REGULAR_FILE, FileMode.TREE);
            assertThat(files.list("docs")).extracting(TreeEntry::name).containsExactly("café.md");
            commit = files.commit(VcChangeDescription.EMPTY);
        }
        try (GitFileAccess files = repository.files().open(commit)) {
            assertThat(files.list("")).isEqualTo(root);
            TreeEntry child = files.list("docs").getFirst();
            assertThat(child.name()).isEqualTo("café.md");
            assertThat(child.objectId()).isEqualTo(files.objectId("docs/café.md"));
            files.delete("docs/café.md");
            assertThat(files.list("")).containsExactly(root.getFirst());
            assertThatThrownBy(() -> files.list("docs")).isInstanceOf(GitRepositoryFileNotFoundException.class);
            files.write("docs/new", new byte[] {3});
            assertThat(files.list("docs")).extracting(TreeEntry::name).containsExactly("new");
            assertThatThrownBy(() -> files.list("docs.txt")).isInstanceOf(GitOperationException.class)
                    .hasMessageContaining("not a directory");
            assertThatThrownBy(() -> files.list("../docs")).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void pinsTheSelectedBranchUntilTheOperationCloses() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        VcRevision.Ref topic = repository.ref("topic");
        VcRevision.Stored first;
        try (GitFileAccess files = repository.files().open(new VcRevision.Absent(Optional.of(topic)))) {
            files.write("file", new byte[] {1});
            first = files.commit(VcChangeDescription.EMPTY);
            repository.updateRef(files.revision(), first);
            assertThat(first.ref()).isEmpty();
        }
        try (GitFileAccess snapshot = repository.files().open(topic)) {
            try (GitFileAccess writer = repository.files().open(topic)) {
                writer.write("file", new byte[] {2});
                VcRevision.Stored commit = writer.commit(VcChangeDescription.EMPTY);
                repository.updateRef(writer.revision(), commit);
            }
            VcRevision.Stored pinned = (VcRevision.Stored) snapshot.revision();
            assertThat(pinned.ref()).contains(topic);
            assertThat(pinned).isEqualTo(first);
            assertThat(snapshot.readBytes("file")).containsExactly(1);
            byte[] original = repository.files().read(pinned, files -> files.readBytes("file"));
            assertThat(original).containsExactly(1);
            byte[] updated = repository.files().read(topic, files -> files.readBytes("file"));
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
        for (VcRevision.ReadTarget target : List.of(new VcRevision.Absent(), new VcRevision.Stored(head))) {
            try (GitFileAccess files = repository.files().open(target)) {
                files.write("file", new byte[] {1});
                VcRevision.Stored commit = files.commit(VcChangeDescription.EMPTY);
                assertThatThrownBy(() -> repository.updateRef(files.revision(), commit))
                        .isInstanceOf(IllegalStateException.class).hasMessage("Missing source ref");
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
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("file", message.getBytes(StandardCharsets.UTF_8));
                VcRevision.Stored created = access.commit(new VcChangeDescription(author, message));
                repository.updateRef(access.revision(), created);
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
        try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
            access.write("file", new byte[] {1});
            VcRevision.Stored created = access.commit(new VcChangeDescription(null, message));
            repository.updateRef(access.revision(), created);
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
            try (GitFileAccess access = repository.files().open(
                    new VcRevision.Absent(Optional.of(repository.ref("topic"))))) {
                access.write("file", new byte[] {1});
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
                repository.updateRef(access.revision(), commit);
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
            try (GitFileAccess access = repository.files().open(
                    new VcRevision.Absent(Optional.of(repository.ref("other"))))) {
                access.write("file", new byte[] {2});
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "second"));
                repository.updateRef(access.revision(), commit);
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
            try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
                fileAccess.write("nested/keep", new byte[] {7});
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "initial"));
                repository.updateRef(fileAccess.revision(), commit);
            }

            initialize(repository, "main");
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("orion.xml", FileMode.REGULAR_FILE, 3, input(1, 2, 3));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "config"));
                repository.updateRef(access.revision(), commit);
            }

            assertThat(
                            repository
                                    .files()
                                    .<byte[], Exception>read(
                                            repository.ref("main"),
                                            file -> file.readBytes("nested/keep")))
                    .isEqualTo(new byte[] {7});
            assertThat(
                            repository
                                    .files()
                                    .<byte[], Exception>read(
                                            repository.ref("main"),
                                            file -> file.readBytes("orion.xml")))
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
            assertThatThrownBy(() -> repository.files().read(repository.ref("main"), access -> {
                access.write("orion.xml", FileMode.REGULAR_FILE, 1, new BufferedByteInputV2(input));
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
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("orion.xml", FileMode.REGULAR_FILE, 1, input(1));
                VcRevision.Stored winner;
                try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
                    fileAccess.write("orion.xml", new byte[] {2});
                    winner = fileAccess.commit(
                            new VcChangeDescription(VcChangeAuthor.EMPTY, "winner"));
                    repository.updateRef(fileAccess.revision(), winner);
                }

                VcRevision.Stored commit = access.commit(VcChangeDescription.EMPTY);
                assertThatThrownBy(() -> repository.updateRef(access.revision(), commit))
                        .isInstanceOfSatisfying(GitRefConflictException.class, conflict -> {
                            assertThat(conflict.actual()).contains(new ObjectId(winner.value()));
                            assertThat(conflict.update().newId().orElseThrow())
                                    .isNotEqualTo(new ObjectId(winner.value()));
                        });
            }

            assertThat(
                            repository
                                    .files()
                                    .<byte[], Exception>read(
                                            repository.ref("main"),
                                            file -> file.readBytes("orion.xml")))
                    .isEqualTo(new byte[] {2});
        }
    }

    @Test
    void rejectsTruncatedInputWithoutPublishing() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            String base = repository.refs().get("refs/heads/main");
            try (GitFileAccess access = repository.files().open(repository.ref("main"));
                 BufferedByteInputV2 truncated = input(1)) {
                assertThatThrownBy(() -> access.write("orion.xml", FileMode.REGULAR_FILE, 2, truncated))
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
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                for (String name : List.of("first", "second")) {
                    try (BufferedByteInputV2 input =
                            new BufferedByteInputV2(Files.newInputStream(source))) {
                        access.write(name, FileMode.REGULAR_FILE, Files.size(source), input);
                        assertThat(input.buffer()).isNull();
                    }
                }
                Files.delete(source);
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "stream"));
                repository.updateRef(access.revision(), commit);
            }

            byte[] content =
                    repository
                            .files()
                            .read(
                                    repository.ref("main"),
                                    file -> file.readBytes("second"));
            assertThat(content).hasSize(8192 * 512).containsOnly((byte) 37);
        }
    }

    @Test
    void rejectsExplicitCreationWhenTheBranchAlreadyExists() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("orion.xml", FileMode.REGULAR_FILE, 1, input(1));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "winner"));
                repository.updateRef(access.revision(), commit);
            }

            String winner = repository.refs().get("refs/heads/main");
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("orion.xml", FileMode.REGULAR_FILE, 1, input(2));
                VcRevision.Stored created = access.commit(VcChangeDescription.EMPTY);
                RefUpdate update = RefUpdate.fromWire("refs/heads/main", "0".repeat(40), created.value());
                assertThatThrownBy(() ->
                        GitOperationException.requireSuccess(List.of(repository.updateRef(update))))
                        .isInstanceOf(GitRepositoryConcurrentUpdateException.class);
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
            try (GitFileAccess access = repository.files().open(repository.ref("base"))) {
                access.write("material.p12", FileMode.REGULAR_FILE, 1, input(1));
                created = access.commit(VcChangeDescription.EMPTY);
                GitOperationException.requireSuccess(
                        List.of(
                                repository.updateRef(RefUpdate.fromWire(
                                        "refs/heads/" + branch, "0".repeat(40), created.value()))));
            }
            assertThat(repository.refs()).containsEntry("refs/heads/" + branch, created.value());
            byte[] bytes = repository.files().read(created, access -> access.readFile("material.p12",
                    (type, size, base, input) -> input.readBytes(Math.toIntExact(size))));
            assertThat(bytes).containsExactly(1);
        }
    }

    @Test
    void streamsTheRequestedRevisionAfterTheBranchMoves() throws Exception {
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            initialize(repository, "main");
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("orion.xml", FileMode.REGULAR_FILE, 3, input(1, 2, 3));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
                repository.updateRef(access.revision(), commit);
            }

            ObjectId first = new ObjectId(repository.refs().get("refs/heads/main"));
            initialize(repository, "main");
            try (GitFileAccess access = repository.files().open(repository.ref("main"))) {
                access.write("orion.xml", FileMode.REGULAR_FILE, 1, input(4));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "second"));
                repository.updateRef(access.revision(), commit);
            }

            byte[] previous = repository.files().read(new VcRevision.Stored(first.toHex()), access -> access.readFile("orion.xml",
                    (type, size, base, input) -> input.readBytes(Math.toIntExact(size))));
            assertThat(previous).containsExactly(1, 2, 3);
            ObjectId current = new ObjectId(repository.refs().get("refs/heads/main"));
            byte[] latest = repository.files().read(new VcRevision.Stored(current.toHex()), access -> access.readFile("orion.xml",
                    (type, size, base, input) -> input.readBytes(Math.toIntExact(size))));
            assertThat(latest).containsExactly(4);
            IOException failure = new IOException("reader failed");
            assertThatThrownBy(
                            () ->
                                    repository
                                            .files()
                                            .read(
                                                    new VcRevision.Stored(current.toHex()),
                                                    access ->
                                                            access.readFile(
                                                                    "orion.xml",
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
            String result = repository.files().read(repository.ref("main"), access -> {
                try (BufferedByteInputV2 input = input(1)) {
                    access.write("orion.xml", FileMode.REGULAR_FILE, 1, input);
                }
                return "result";
            });
            assertThat(result).isEqualTo("result");
            assertThat(repository.refs()).containsEntry("refs/heads/main", base);
            assertThatThrownBy(() -> repository.files().read(repository.ref("main"),
                    access -> access.readBytes("orion.xml"))).isInstanceOf(GitRepositoryFileNotFoundException.class);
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
