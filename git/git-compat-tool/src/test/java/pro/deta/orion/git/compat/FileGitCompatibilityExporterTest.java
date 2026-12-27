package pro.deta.orion.git.compat;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.fileapi.GitEntry;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.read.GitObjectLinks;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.ObjectId;

import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileGitCompatibilityExporterTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(strings = {"bootstrap", "bootstrap-config", "bootstrap-material-set", "proxy/system/demo",
            "bootstrap/proxy-test", "bootstrap%2Fproxy-test", "bootstrap%5Cproxy-test"})
    void rejectsExistingReservedRepository(String input) throws IOException {
        Path store = root.resolve("store");
        Path output = root.resolve("export.git");
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse(input)).valueOrFailure("seed")) {
            assertThat(source.name()).isEqualTo(RepositoryName.parse(input).value());
        }
        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, input, output))
                .isInstanceOf(IOException.class)
                .hasMessage("Source repository does not exist: " + input);
        assertThat(output).doesNotExist();
    }

    @ParameterizedTest
    @CsvSource({"040000, TREE", "0040000, TREE", "0100644, REGULAR_FILE", "000100644, REGULAR_FILE",
            "100600, REGULAR_FILE", "100655, REGULAR_FILE", "100664, REGULAR_FILE",
            "100744, EXECUTABLE_FILE", "100777, EXECUTABLE_FILE", "120777, SYMLINK", "167777, GITLINK"})
    void normalizesHistoricalModesOnlyWhenRewritingTrees(String mode, FileMode expected) throws Exception {
        Path store = root.resolve("store");
        ObjectId original;
        ObjectId canonical;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId blob = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId child = expected == FileMode.TREE
                    ? source.writeObject(GitObjectType.TREE, entry("file", blob)) : blob;
            byte[] raw = entry("a", mode, child);
            byte[] normalized = entry("a", expected.code(), child);
            original = source.writeObject(GitObjectType.TREE, raw);
            canonical = source.writeObject(GitObjectType.TREE, normalized);
            ObjectId parent = source.writeObject(GitObjectType.COMMIT, commit(original, null, "first"));
            ObjectId tip = source.writeObject(GitObjectType.COMMIT, commit(canonical, parent, "second"));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), tip.toHex()));

            GitObjectLinks links = links(raw);
            if (expected == FileMode.GITLINK) assertThat(links.targets()).isEmpty();
            else assertThat(links.targets()).containsExactly(child);
            try (GitFileAccess files = source.openFiles(new VcRevision.Stored(parent.toHex()))) {
                GitEntry a = files.entry("a");
                assertThat(a.mode()).isEqualTo(expected);
                assertThat(a.isSymlink()).isEqualTo(expected == FileMode.SYMLINK);
                assertThat(a.isExecutable()).isEqualTo(expected == FileMode.EXECUTABLE_FILE);
                assertThat(files.root().objectId()).isEqualTo(original);
                files.entry("b").write(new byte[]{1});
                ObjectId preview = files.root().objectId();
                VcRevision.Stored edited = files.commit(VcChangeDescription.EMPTY);
                try (GitFileAccess reopened = source.openFiles(edited)) {
                    assertThat(reopened.root().objectId()).isEqualTo(preview);
                    assertThat(source.readObject(preview).orElseThrow().data())
                            .isEqualTo(tree(normalized, entry("b", blob)));
                }
            }
            assertThat(source.readObject(original).orElseThrow().data()).isEqualTo(raw);
        }
        Path output = root.resolve("demo.git");
        new FileGitCompatibilityExporter().export(store, "demo", output);
        assertThat(Files.readAllLines(output.resolve("orion-export/object-map.tsv")))
                .contains(original.toHex() + "\t" + canonical.toHex(), canonical.toHex() + "\t" + canonical.toHex());
        try (Repository git = new FileRepositoryBuilder().setGitDir(output.toFile()).build();
             RevWalk walk = new RevWalk(git)) {
            RevCommit tip = walk.parseCommit(git.resolve("refs/heads/main"));
            assertThat(tip.getTree().name()).isEqualTo(canonical.toHex());
            assertThat(walk.parseCommit(tip.getParent(0)).getTree().name()).isEqualTo(canonical.toHex());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "000", "+100644", "100648", "150000", "177777", "300644", "400000100644"})
    void rejectsMalformedTreeModesAcrossReaders(String mode) throws Exception {
        Path store = root.resolve("store");
        ObjectId tree;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId blob = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            byte[] raw = entry("a", mode, blob);
            tree = source.writeObject(GitObjectType.TREE, raw);
            ObjectId parent = source.writeObject(GitObjectType.COMMIT, commit(tree, null, "bad"));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), parent.toHex()));
            assertThatThrownBy(() -> links(raw)).isInstanceOf(IOException.class);
            assertThatThrownBy(() -> source.ref("main").open()).cause()
                    .isInstanceOf(GitOperationException.class).hasMessageContaining(tree.toHex());
        }
        Path output = root.resolve("demo.git");
        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, "demo", output))
                .isInstanceOf(IOException.class).hasMessageContaining(tree.toHex());
        assertThat(output).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ".", "..", "a/b"})
    void rejectsInvalidNamesWhenOpeningOrExportingDirectories(String name) throws Exception {
        Path store = root.resolve("store");
        ObjectId tree;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId first = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId second = source.writeObject(GitObjectType.BLOB, new byte[]{2});
            byte[] raw = tree(entry(name, first), entry("z", second));
            if (name.isEmpty()) {
                assertThatThrownBy(() -> links(raw)).isInstanceOf(IOException.class);
            } else {
                assertThat(links(raw).targets()).containsExactly(first, second);
            }
            tree = source.writeObject(GitObjectType.TREE, raw);
            ObjectId tip = source.writeObject(GitObjectType.COMMIT, commit(tree, null, "bad name"));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), tip.toHex()));
            assertThatThrownBy(() -> source.ref("main").open()).cause()
                    .isInstanceOf(GitOperationException.class).hasMessageContaining(tree.toHex());
        }
        Path output = root.resolve("demo.git");
        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, "demo", output))
                .isInstanceOf(IOException.class).hasMessageContaining(tree.toHex());
        assertThat(output).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {".gitignore", "...", "\u0080"})
    void preservesRawNamesWhenOpeningAndExportingDirectories(String name) throws Exception {
        Path store = root.resolve("store");
        byte[] raw;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId blob = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            raw = tree(("100644 " + name + "\0").getBytes(StandardCharsets.ISO_8859_1), blob.toBytes());
            assertThat(links(raw).targets()).containsExactly(blob);
            ObjectId tree = source.writeObject(GitObjectType.TREE, raw);
            ObjectId tip = source.writeObject(GitObjectType.COMMIT, commit(tree, null, "raw name"));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), tip.toHex()));
            try (GitFileAccess files = source.openFiles(new VcRevision.Stored(tip.toHex()))) {
                List<GitEntry> entries = files.root().list();
                assertThat(entries).hasSize(1);
                assertThat(entries.getFirst().objectId()).isEqualTo(blob);
            }
        }
        Path output = root.resolve("demo.git");
        new FileGitCompatibilityExporter().export(store, "demo", output);
        try (Repository git = new FileRepositoryBuilder().setGitDir(output.toFile()).build()) {
            assertThat(git.open(git.resolve("refs/heads/main^{tree}"), Constants.OBJ_TREE).getBytes())
                    .isEqualTo(raw);
        }
    }

    @Test
    void listsCommitsAndExportsTheSameGitTreeOrder() throws Exception {
        Path store = root.resolve("store");
        byte[] expectedParent;
        byte[] expected;
        ObjectId preview;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository");
             ObjectInserter.Formatter formatter = new ObjectInserter.Formatter()) {
            ObjectId low = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId high = source.writeObject(GitObjectType.BLOB, new byte[]{2});
            byte[] first = tree("100644 \u0080\0".getBytes(StandardCharsets.ISO_8859_1), low.toBytes());
            byte[] last = tree("100644 \u00ff\0".getBytes(StandardCharsets.ISO_8859_1), high.toBytes());
            expectedParent = tree(first, last);
            ObjectId rootTree = source.writeObject(GitObjectType.TREE, tree(last, first));
            ObjectId parent = source.writeObject(GitObjectType.COMMIT, commit(rootTree, null, "unsorted"));
            ObjectId before = source.writeObject(GitObjectType.BLOB, new byte[]{3});
            ObjectId after = source.writeObject(GitObjectType.BLOB, new byte[]{4});
            ObjectId directory = new ObjectId(formatter.idFor(Constants.OBJ_TREE, entry("file", low)).name());
            expected = tree(entry("a.c", before), entry("a", 040000, directory),
                    entry("a0", after), first, last);
            VcRevision.Stored edited;
            try (GitFileAccess files = source.openFiles(new VcRevision.Stored(parent.toHex()))) {
                files.entry("a0").write(new byte[]{4});
                files.entry("a/file").write(new byte[]{1});
                files.entry("a.c").write(new byte[]{3});
                List<ObjectId> ids = new ArrayList<>();
                for (GitEntry child : files.root().list()) ids.add(child.objectId());
                assertThat(ids).containsExactly(before, directory, after, low, high);
                preview = files.root().objectId();
                assertThat(preview.toHex()).isEqualTo(formatter.idFor(Constants.OBJ_TREE, expected).name());
                edited = files.commit(VcChangeDescription.EMPTY);
            }
            try (GitFileAccess reopened = source.openFiles(edited)) {
                assertThat(reopened.root().objectId()).isEqualTo(preview);
                assertThat(source.readObject(preview).orElseThrow().data()).isEqualTo(expected);
            }
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), edited.value()));
        }
        Path output = root.resolve("demo.git");
        new FileGitCompatibilityExporter().export(store, "demo", output);
        try (Repository git = new FileRepositoryBuilder().setGitDir(output.toFile()).build()) {
            org.eclipse.jgit.lib.ObjectId tree = git.resolve("refs/heads/main^{tree}");
            assertThat(tree.name()).isEqualTo(preview.toHex());
            assertThat(git.open(tree, Constants.OBJ_TREE).getBytes()).isEqualTo(expected);
            assertThat(git.open(git.resolve("refs/heads/main~1^{tree}"), Constants.OBJ_TREE).getBytes())
                    .isEqualTo(expectedParent);
        }
    }

    private static GitObjectLinks links(byte[] raw) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(raw))) {
            return GitObjectLinks.read(GitObjectType.TREE, raw.length, Optional.empty(), input);
        }
    }

    @Test
    void exportsDetachedHeadWithoutAListedBranch() throws Exception {
        Path store = root.resolve("store");
        ObjectId commit;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId tree = source.writeObject(GitObjectType.TREE, new byte[0]);
            commit = source.writeObject(GitObjectType.COMMIT, commit(tree, null, "detached"));
            CommitId target = new CommitId(commit.toBytes());
            source.index().withAccess(index -> {
                index.updateHead(new Head.Detached(target));
                index.apply();
                return null;
            });
        }

        Path output = root.resolve("demo.git");
        new FileGitCompatibilityExporter().export(store, "demo", output);
        try (Repository git = new FileRepositoryBuilder().setGitDir(output.toFile()).build()) {
            assertThat(git.getRefDatabase().exactRef(Constants.HEAD).isSymbolic()).isFalse();
            assertThat(git.resolve(Constants.HEAD)).isNotNull();
            assertThat(git.getRefDatabase().getRefsByPrefix("refs/heads/")).isEmpty();
        }
    }

    @Test
    void exportsUnsortedUnicodeTreeAndRewritesCommitAncestry() throws Exception {
        Path store = root.resolve("store");
        ObjectId originalTree;
        ObjectId originalParent;
        ObjectId originalTip;
        ObjectId blob;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            blob = source.writeObject(GitObjectType.BLOB, "content".getBytes(StandardCharsets.UTF_8));
            originalTree = source.writeObject(GitObjectType.TREE, tree(
                    entry("\uD800\uDC00", blob), entry("\uE000", blob)));
            originalParent = source.writeObject(GitObjectType.COMMIT, commit(originalTree, null, "first"));
            originalTip = source.writeObject(GitObjectType.COMMIT,
                    commit(originalTree, originalParent, "second"));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), originalTip.toHex()));
        }

        Path output = root.resolve("demo.git");
        GitCompatibilityExporter exporter = new FileGitCompatibilityExporter();
        exporter.export(store, "demo", output);

        try (Repository git = new FileRepositoryBuilder().setGitDir(output.toFile()).build();
             RevWalk walk = new RevWalk(git)) {
            RevCommit tip = walk.parseCommit(git.resolve("refs/heads/main"));
            RevCommit parent = walk.parseCommit(tip.getParent(0));
            assertThat(tip.getId().name()).isNotEqualTo(originalTip.toHex());
            assertThat(parent.getId().name()).isNotEqualTo(originalParent.toHex());
            assertThat(tip.getTree().getId()).isEqualTo(parent.getTree().getId());
            assertThat(git.open(tip.getTree().getId(), Constants.OBJ_TREE).getBytes())
                    .isEqualTo(tree(entry("\uE000", blob), entry("\uD800\uDC00", blob)));
            assertThat(git.resolve(Constants.HEAD)).isEqualTo(tip.getId());
        }
        String mapping = Files.readString(output.resolve("orion-export/object-map.tsv"));
        assertThat(mapping).contains(originalTree.toHex(), originalParent.toHex(), originalTip.toHex());
    }

    @Test
    void exportsNestedTreeAndAnnotatedTagInGitDirectoryOrder() throws Exception {
        Path store = root.resolve("store");
        ObjectId blob;
        ObjectId originalTag;
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            blob = source.writeObject(GitObjectType.BLOB, "content".getBytes(StandardCharsets.UTF_8));
            ObjectId child = source.writeObject(GitObjectType.TREE, tree(
                    entry("\uD800\uDC00", blob), entry("\uE000", blob)));
            ObjectId rootTree = source.writeObject(GitObjectType.TREE, tree(
                    entry("a0", blob), entry("a", 040000, child), entry("a.c", blob)));
            ObjectId commit = source.writeObject(GitObjectType.COMMIT, commit(rootTree, null, "tagged"));
            originalTag = source.writeObject(GitObjectType.TAG, ("object " + commit.toHex()
                    + "\ntype commit\ntag v1\ntagger A <a@example.test> 0 +0000\n\nrelease\n")
                    .getBytes(StandardCharsets.UTF_8));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), commit.toHex()));
            source.updateRef(RefUpdate.fromWire("refs/tags/v1", "0".repeat(40), originalTag.toHex()));
        }

        Path output = root.resolve("demo.git");
        new FileGitCompatibilityExporter().export(store, "demo", output);

        try (Repository git = new FileRepositoryBuilder().setGitDir(output.toFile()).build()) {
            org.eclipse.jgit.lib.ObjectId commit = git.resolve("refs/heads/main");
            org.eclipse.jgit.lib.ObjectId tag = git.resolve("refs/tags/v1");
            assertThat(tag.name()).isNotEqualTo(originalTag.toHex());
            assertThat(new String(git.open(tag, Constants.OBJ_TAG).getBytes(), StandardCharsets.UTF_8))
                    .startsWith("object " + commit.name() + "\n");
            try (RevWalk walk = new RevWalk(git)) {
                byte[] rootTree = git.open(walk.parseCommit(commit).getTree(), Constants.OBJ_TREE).getBytes();
                assertThat(rootTree).isEqualTo(tree(entry("a.c", blob),
                        entry("a", 040000, new ObjectId(childId(rootTree, "a").name())),
                        entry("a0", blob)));
                assertThat(git.open(childId(rootTree, "a"), Constants.OBJ_TREE).getBytes())
                        .isEqualTo(tree(entry("\uE000", blob), entry("\uD800\uDC00", blob)));
            }
        }
    }

    @Test
    void rejectsSignedCommitThatWouldNeedARewrittenTreeWithoutPublishingOutput() throws Exception {
        Path store = root.resolve("store");
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId blob = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId tree = source.writeObject(GitObjectType.TREE, tree(
                    entry("\uD800\uDC00", blob), entry("\uE000", blob)));
            String signed = "tree " + tree.toHex() + "\n"
                    + "author A <a@example.test> 0 +0000\n"
                    + "committer A <a@example.test> 0 +0000\n"
                    + "gpgsig -----BEGIN PGP SIGNATURE-----\n"
                    + " dummy\n"
                    + " -----END PGP SIGNATURE-----\n\nmessage\n";
            ObjectId commit = source.writeObject(GitObjectType.COMMIT,
                    signed.getBytes(StandardCharsets.UTF_8));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), commit.toHex()));
        }
        Path output = root.resolve("demo.git");
        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, "demo", output))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Signed commit");
        assertThat(output).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(strings = {"PGP SIGNATURE", "SSH SIGNATURE", "SIGNED MESSAGE"})
    void rejectsSignedTagWhoseTargetCommitChanges(String signature) throws Exception {
        Path store = root.resolve("store");
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId blob = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId tree = source.writeObject(GitObjectType.TREE, tree(
                    entry("\uD800\uDC00", blob), entry("\uE000", blob)));
            ObjectId commit = source.writeObject(GitObjectType.COMMIT, commit(tree, null, "signed tag"));
            String signed = "object " + commit.toHex() + "\ntype commit\ntag v1\n"
                    + "tagger A <a@example.test> 0 +0000\n\nrelease\n"
                    + "-----BEGIN " + signature + "-----\ndummy\n-----END " + signature + "-----\n";
            ObjectId tag = source.writeObject(GitObjectType.TAG, signed.getBytes(StandardCharsets.UTF_8));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), commit.toHex()));
            source.updateRef(RefUpdate.fromWire("refs/tags/v1", "0".repeat(40), tag.toHex()));
        }
        Path output = root.resolve("demo.git");
        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, "demo", output))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Signed tag");
        assertThat(output).doesNotExist();
    }

    @Test
    void rejectsDuplicateNamesEvenWhenGitSortPlacesAnotherEntryBetweenThem() throws Exception {
        Path store = root.resolve("store");
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository source = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            ObjectId blob = source.writeObject(GitObjectType.BLOB, new byte[]{1});
            ObjectId directory = source.writeObject(GitObjectType.TREE, tree(entry("x", blob)));
            ObjectId rootTree = source.writeObject(GitObjectType.TREE, tree(
                    entry("a", blob), entry("a.c", blob), entry("a", 040000, directory)));
            ObjectId commit = source.writeObject(GitObjectType.COMMIT, commit(rootTree, null, "duplicate"));
            source.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), commit.toHex()));
        }
        Path output = root.resolve("demo.git");
        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, "demo", output))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("duplicate entry names");
        assertThat(output).doesNotExist();
    }

    @Test
    void preservesAnEmptyDirectoryCreatedBeforePublication() throws Exception {
        Path staged = Files.createDirectory(root.resolve("staged"));
        Files.writeString(staged.resolve("HEAD"), "ref: refs/heads/main\n");
        Path output = Files.createDirectory(root.resolve("demo.git"));

        assertThatThrownBy(() -> FileGitCompatibilityExporter.publishRepository(staged, output))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(output).isEmptyDirectory();
        assertThat(staged.resolve("HEAD")).isRegularFile();
    }

    @Test
    void removesItsOutputDirectoryIfPublicationFailsBeforeInstallingHead() throws Exception {
        Path staged = Files.createDirectory(root.resolve("staged"));
        Files.createDirectory(staged.resolve("objects"));
        Path output = root.resolve("demo.git");

        assertThatThrownBy(() -> FileGitCompatibilityExporter.publishRepository(staged, output))
                .isInstanceOf(java.nio.file.NoSuchFileException.class);
        assertThat(output).doesNotExist();
    }

    @Test
    void preservesAnExistingOutputDirectory() throws Exception {
        Path store = root.resolve("store");
        try (GitStorage storage = GitStorage.file(store, testRuntime.events());
             NativeGitRepository ignored = storage.create(RepositoryName.parse("demo"))
                     .valueOrFailure("source repository")) {
            // The output check runs before object conversion.
        }
        Path output = Files.createDirectory(root.resolve("demo.git"));
        Files.writeString(output.resolve("marker"), "existing");

        assertThatThrownBy(() -> new FileGitCompatibilityExporter().export(store, "demo", output))
                .isInstanceOf(FileAlreadyExistsException.class);
        assertThat(Files.readString(output.resolve("marker"))).isEqualTo("existing");
    }

    private static org.eclipse.jgit.lib.ObjectId childId(byte[] tree, String name) {
        byte[] prefix = ("40000 " + name + "\0").getBytes(StandardCharsets.UTF_8);
        for (int offset = 0; offset <= tree.length - prefix.length - 20; offset++) {
            boolean found = true;
            for (int index = 0; index < prefix.length; index++) {
                found &= tree[offset + index] == prefix[index];
            }
            if (found) {
                return org.eclipse.jgit.lib.ObjectId.fromRaw(tree, offset + prefix.length);
            }
        }
        throw new AssertionError("Tree does not contain " + name);
    }

    private static byte[] commit(ObjectId tree, ObjectId parent, String message) {
        String header = "tree " + tree.toHex() + "\n"
                + (parent == null ? "" : "parent " + parent.toHex() + "\n")
                + "author A <a@example.test> 0 +0000\n"
                + "committer A <a@example.test> 0 +0000\n\n"
                + message + "\n";
        return header.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] tree(byte[]... entries) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] entry : entries) {
            output.writeBytes(entry);
        }
        return output.toByteArray();
    }

    private static byte[] entry(String name, ObjectId objectId) {
        return entry(name, 0100644, objectId);
    }

    private static byte[] entry(String name, int mode, ObjectId objectId) {
        return entry(name, Integer.toOctalString(mode), objectId);
    }

    private static byte[] entry(String name, String mode, ObjectId objectId) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        output.writeBytes((mode + " " + name + "\0").getBytes(StandardCharsets.UTF_8));
        output.writeBytes(objectId.toBytes());
        return output.toByteArray();
    }
}
