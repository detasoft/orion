package pro.deta.orion.git.nativestorage;

import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.fileapi.GitFileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.fileapi.GitEntry;
import pro.deta.orion.git.fileapi.GitFile;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import pro.deta.orion.util.VcChangeAuthor;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription;
import org.eclipse.jgit.internal.storage.dfs.InMemoryRepository;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.FileMode;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectChecker;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.ObjectInserter;
import org.eclipse.jgit.lib.TreeFormatter;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static pro.deta.orion.git.parser.v2.data.FileMode.EXECUTABLE_FILE;
import static pro.deta.orion.git.parser.v2.data.FileMode.SYMLINK;

class NativeGitFileModesTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path directory;

    @Test
    void savesExplicitModesForNewFilesAndUpdatesIncludingModeOnlyChanges() throws Exception {
        NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository");
        byte[] script = bytes("#!/bin/sh\nexit 0\n");
        Map<String, byte[]> initial = Map.of(
                "run.sh", script,
                "next.sh", script,
                "link", bytes("run.sh"));
        GitFileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
            fileAccess.entry("run.sh").write(EXECUTABLE_FILE, script);
            fileAccess.entry("next.sh").write(script);
            fileAccess.entry("link").write(SYMLINK, bytes("run.sh"));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "create"));
            repository.updateRef(fileAccess.revision(), commit);
        }

        assertContents(repository, initial);

        Map<String, byte[]> updated = Map.of(
                "run.sh", bytes("updated"),
                "next.sh", script,
                "link", bytes("next.sh"));
        GitFileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
            fileAccess.entry("run.sh").write(pro.deta.orion.git.parser.v2.data.FileMode.REGULAR_FILE,
                    bytes("updated"));
            fileAccess.entry("next.sh").write(EXECUTABLE_FILE, script);
            fileAccess.entry("link").write(SYMLINK, bytes("next.sh"));
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "update"));
            repository.updateRef(fileAccess.revision(), commit);
        }

        NativeGitRepository reopened = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .find("demo").valueOrFailure("repository");
        assertContents(reopened, updated);
        try (InMemoryRepository observed = new InMemoryRepository(new DfsRepositoryDescription())) {
            copyPacks(reopened, observed);
            try (RevWalk walk = new RevWalk(observed)) {
                RevCommit commit = walk.parseCommit(ObjectId.fromString(reopened.refs().get("refs/heads/main")));
                RevCommit parent = walk.parseCommit(commit.getParent(0));
                try (TreeWalk original = TreeWalk.forPath(observed, "run.sh", parent.getTree())) {
                    assertThat(original.getFileMode(0)).isEqualTo(FileMode.EXECUTABLE_FILE);
                    assertThat(observed.open(original.getObjectId(0)).getBytes()).isEqualTo(script);
                }
                try (TreeWalk original = TreeWalk.forPath(observed, "link", parent.getTree())) {
                    assertThat(original.getFileMode(0)).isEqualTo(FileMode.SYMLINK);
                    assertThat(observed.open(original.getObjectId(0)).getBytes()).isEqualTo(bytes("run.sh"));
                }
                try (TreeWalk original = TreeWalk.forPath(observed, "next.sh", parent.getTree())) {
                    assertThat(original.getFileMode(0)).isEqualTo(FileMode.REGULAR_FILE);
                    assertEntry(observed, commit, "next.sh", FileMode.EXECUTABLE_FILE, original.getObjectId(0));
                }
                for (Map.Entry<String, byte[]> entry : updated.entrySet()) {
                    try (TreeWalk tree = TreeWalk.forPath(observed, entry.getKey(), commit.getTree())) {
                        FileMode expectedMode = switch (entry.getKey()) {
                            case "next.sh" -> FileMode.EXECUTABLE_FILE;
                            case "link" -> FileMode.SYMLINK;
                            default -> FileMode.REGULAR_FILE;
                        };
                        assertThat(tree.getFileMode(0)).isEqualTo(expectedMode);
                        assertThat(observed.open(tree.getObjectId(0)).getBytes())
                                .isEqualTo(entry.getValue());
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesUntouchedModesAndIdsAcrossFileSaveAndReopen(boolean withGitlink) throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.file(directory, testRuntime.events());
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
        ObjectId executable = write(repository, GitObjectType.BLOB, bytes("#!/bin/sh\nexit 0\n"));
        ObjectId link = write(repository, GitObjectType.BLOB, bytes("run.sh"));
        ObjectId module = ObjectId.fromString("1".repeat(40));
        TreeFormatter nested = new TreeFormatter();
        nested.append("link", FileMode.SYMLINK, link);
        if (withGitlink) {
            nested.append("module", FileMode.GITLINK, module);
        }
        nested.append("run.sh", FileMode.EXECUTABLE_FILE, executable);
        ObjectId nestedId = write(repository, GitObjectType.TREE, nested.toByteArray());
        TreeFormatter root = new TreeFormatter();
        root.append("nested", FileMode.TREE, nestedId);
        ObjectId tree = write(repository, GitObjectType.TREE, root.toByteArray());
        ObjectId initial = write(repository, GitObjectType.COMMIT, bytes("tree " + tree.name()
                + "\nauthor A <a@test> 0 +0000\ncommitter A <a@test> 0 +0000\n\ninitial\n"));
        assertThat(repository.updateRef(
                RefUpdate.fromWire("refs/heads/main", "0".repeat(40), initial.name())).status())
                .isEqualTo(RefUpdateResult.Status.APPLIED);

        try (GitFileAccess files = repository.files().open(repository.ref("main"))) {
            assertThat(files.entry("nested/link").isSymlink()).isTrue();
            assertThat(files.entry("nested/run.sh").isExecutable()).isTrue();
            assertThat(files.entry("nested/run.sh").isFile()).isTrue();
            if (withGitlink) {
                GitEntry submodule = files.entry("nested/module");
                assertThat(submodule.isSubmodule()).isTrue();
                assertThat(submodule.objectId().toHex()).isEqualTo(module.name());
                assertThatThrownBy(submodule::readBytes).isInstanceOf(GitOperationException.class);
            }
            for (String path : withGitlink ? List.of("nested", "nested/module") : List.of("nested")) {
                GitFile bound = new GitFile(provider, "demo", "main", path);
                assertThatThrownBy(() -> bound.exists(bound.revision().orElseThrow()))
                        .isInstanceOf(GitOperationException.class).hasMessageContaining(path);
            }
        }
        assertThatCode(
                        () -> {
                            GitFileTestSupport.initialize(repository, "main");
                            try (GitFileAccess fileAccess =
                                    repository.files().open(repository.ref("main"))) {
                                fileAccess.entry("config.txt").write(bytes("updated"));
                                VcRevision.Stored commit = fileAccess.commit(
                                        new VcChangeDescription(
                                                VcChangeAuthor.EMPTY, "update"));
                                repository.updateRef(fileAccess.revision(), commit);
                            }
                        })
                .doesNotThrowAnyException();

        NativeGitRepository reopened = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .find("demo").valueOrFailure("repository");
        try (InMemoryRepository observed = new InMemoryRepository(new DfsRepositoryDescription())) {
            copyPacks(reopened, observed);
            try (RevWalk walk = new RevWalk(observed)) {
                RevCommit commit = walk.parseCommit(ObjectId.fromString(reopened.refs().get("refs/heads/main")));
                assertEntry(observed, commit, "nested/run.sh", FileMode.EXECUTABLE_FILE, executable);
                assertEntry(observed, commit, "nested/link", FileMode.SYMLINK, link);
                if (withGitlink) {
                    assertEntry(observed, commit, "nested/module", FileMode.GITLINK, module);
                }
                assertEntry(observed, commit, "nested", FileMode.TREE, nestedId);
                assertThat(commit.getParent(0).getId()).isEqualTo(initial);
            }
        }
    }

    @Test
    void preservesUnicodeFilesAcrossInternalSaveUpdateAndReopen() throws Exception {
        Map<String, byte[]> files = Map.of(
                "\uE000", bytes("private-use name"),
                "\uD800\uDC00", bytes("supplementary name"),
                "nested/\uE000", bytes("nested private-use name"),
                "nested/\uD800\uDC00", bytes("../\uE000"),
                "a.c", bytes("sibling before directory"),
                "a/x", bytes("nested sibling"),
                "a0", bytes("sibling after directory"));
        Map<String, byte[]> expected = new LinkedHashMap<>(files);
        byte[] updated = bytes("updated nested sibling");
        expected.put("a/x", updated);
        Map<String, FileMode> modes = Map.of("\uE000", FileMode.EXECUTABLE_FILE,
                "nested/\uD800\uDC00", FileMode.SYMLINK);
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            GitFileTestSupport.initialize(repository, "main");
            try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
                for (Map.Entry<String, byte[]> fileEntry : files.entrySet()) {
                    pro.deta.orion.git.parser.v2.data.FileMode mode =
                            switch (fileEntry.getKey()) {
                                case "\uE000" -> EXECUTABLE_FILE;
                                case "nested/\uD800\uDC00" -> SYMLINK;
                                default -> pro.deta.orion.git.parser.v2.data.FileMode.REGULAR_FILE;
                            };
                    fileAccess.entry(fileEntry.getKey()).write(mode, fileEntry.getValue());
                }
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "create"));
                repository.updateRef(fileAccess.revision(), commit);
            }

            assertGitTreeOrdering(repository);
            assertContents(repository, files, modes);

            GitFileTestSupport.initialize(repository, "main");
            try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
                fileAccess.entry("a/x").write(updated);
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "update"));
                repository.updateRef(fileAccess.revision(), commit);
            }

            assertGitTreeOrdering(repository);
            assertContents(repository, expected, modes);
        }

        try (NativeGitRepository reopened = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .find("demo").valueOrFailure("repository")) {
            assertContents(reopened, expected, modes);
        }
    }

    @Test
    void preservesImportedUnicodeFilesWhenSavingAnotherFile() throws Exception {
        byte[] executable = bytes("executable");
        byte[] link = bytes("\uE000");
        Map<String, byte[]> files = Map.of(
                "\uE000", executable, "\uD800\uDC00", link,
                "nested/\uE000", executable, "nested/\uD800\uDC00", link);
        byte[] configuration = bytes("updated configuration");
        Map<String, byte[]> expected = new LinkedHashMap<>(files);
        expected.put("config.txt", configuration);
        Map<String, FileMode> modes = Map.of(
                "\uE000", FileMode.EXECUTABLE_FILE, "nested/\uE000", FileMode.EXECUTABLE_FILE,
                "\uD800\uDC00", FileMode.SYMLINK, "nested/\uD800\uDC00", FileMode.SYMLINK);
        try (NativeGitRepository repository = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .create("demo").valueOrFailure("repository")) {
            ObjectId executableId = write(repository, GitObjectType.BLOB, executable);
            ObjectId linkId = write(repository, GitObjectType.BLOB, link);
            TreeFormatter nested = new TreeFormatter();
            nested.append("\uE000", FileMode.EXECUTABLE_FILE, executableId);
            nested.append("\uD800\uDC00", FileMode.SYMLINK, linkId);
            ObjectId nestedId = write(repository, GitObjectType.TREE, nested.toByteArray());
            TreeFormatter root = new TreeFormatter();
            root.append("nested", FileMode.TREE, nestedId);
            root.append("\uE000", FileMode.EXECUTABLE_FILE, executableId);
            root.append("\uD800\uDC00", FileMode.SYMLINK, linkId);
            ObjectId tree = write(repository, GitObjectType.TREE, root.toByteArray());
            ObjectId initial = write(repository, GitObjectType.COMMIT, bytes("tree " + tree.name()
                    + "\nauthor A <a@test> 0 +0000\ncommitter A <a@test> 0 +0000\n\nimported\n"));
            assertThat(repository.updateRef(
                    RefUpdate.fromWire("refs/heads/main", "0".repeat(40), initial.name())).status())
                    .isEqualTo(RefUpdateResult.Status.APPLIED);
            assertContents(repository, files, modes);

            GitFileTestSupport.initialize(repository, "main");
            try (GitFileAccess fileAccess = repository.files().open(repository.ref("main"))) {
                fileAccess.entry("config.txt").write(configuration);
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "update"));
                repository.updateRef(fileAccess.revision(), commit);
            }

            assertGitTreeOrdering(repository);
            assertContents(repository, expected, modes);
        }

        try (NativeGitRepository reopened = NativeGitRepositoryProvider.file(directory, testRuntime.events())
                .find("demo").valueOrFailure("repository")) {
            assertContents(reopened, expected, modes);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesDistinctRawNamesWhenSavingANeighbor(boolean nested) throws Exception {
        String prefix = nested ? "nested/" : "";
        ObjectId executable;
        ObjectId link;
        try (NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(directory, testRuntime.events())) {
            NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
            executable = write(repository, GitObjectType.BLOB, bytes("executable"));
            link = write(repository, GitObjectType.BLOB, bytes("target"));
            TreeFormatter tree = new TreeFormatter();
            tree.append(new byte[]{(byte) 0x80}, FileMode.EXECUTABLE_FILE, executable);
            tree.append(new byte[]{(byte) 0x81}, FileMode.SYMLINK, link);
            ObjectId treeId = write(repository, GitObjectType.TREE, tree.toByteArray());
            if (nested) {
                TreeFormatter root = new TreeFormatter();
                root.append("nested", FileMode.TREE, treeId);
                treeId = write(repository, GitObjectType.TREE, root.toByteArray());
            }
            ObjectId initial = write(repository, GitObjectType.COMMIT, bytes("tree " + treeId.name()
                    + "\nauthor A <a@test> 0 +0000\ncommitter A <a@test> 0 +0000\n\nimported\n"));
            assertThat(repository.updateRef(
                    RefUpdate.fromWire("refs/heads/main", "0".repeat(40), initial.name())).status())
                    .isEqualTo(RefUpdateResult.Status.APPLIED);
            try (GitFileAccess file =
                    repository.files().open(repository.ref("main"))) {
                file.entry(prefix + "config.txt").write(bytes("updated"));
                VcRevision.Stored commit = file.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "update"));
                repository.updateRef(file.revision(), commit);
            }
        }

        try (NativeGitRepositoryProvider provider =
                     NativeGitRepositoryProvider.file(directory, testRuntime.events());
             InMemoryRepository observed = new InMemoryRepository(new DfsRepositoryDescription());
             RevWalk revisions = new RevWalk(observed);
             TreeWalk tree = new TreeWalk(observed)) {
            NativeGitRepository reopened = provider.find("demo").valueOrFailure("repository");
            copyPacks(reopened, observed);
            ObjectId tip = ObjectId.fromString(reopened.refs().get("refs/heads/main"));
            RevCommit commit = revisions.parseCommit(tip);
            tree.addTree(commit.getTree());
            tree.setRecursive(true);
            HexFormat hex = HexFormat.of();
            Map<String, Map.Entry<FileMode, ObjectId>> entries = new LinkedHashMap<>();
            while (tree.next()) {
                String rawPath = hex.formatHex(tree.getRawPath());
                entries.put(rawPath, Map.entry(tree.getFileMode(0), tree.getObjectId(0)));
            }
            String prefixBytes = hex.formatHex(bytes(prefix));
            assertThat(entries)
                    .containsEntry(prefixBytes + "80", Map.entry(FileMode.EXECUTABLE_FILE, executable))
                    .containsEntry(prefixBytes + "81", Map.entry(FileMode.SYMLINK, link))
                    .containsKey(hex.formatHex(bytes(prefix + "config.txt")))
                    .hasSize(3);
            VcRevision.Stored edited;
            try (GitFileAccess files = reopened.files().open(reopened.ref("main"))) {
                List<GitEntry> children = files.entry(prefix).list();
                GitEntry script = children.get(1);
                GitEntry symlink = children.get(2);
                assertThat(script.name()).isEqualTo(symlink.name());
                assertThat(script).isNotEqualTo(symlink);
                assertThat(script.readBytes()).isEqualTo(bytes("executable"));
                script.write(bytes("changed"));
                assertThat(script.readBytes()).isEqualTo(bytes("changed"));
                assertThat(symlink.readBytes()).isEqualTo(bytes("target"));
                edited = files.commit(VcChangeDescription.EMPTY);
            }
            try (GitFileAccess files = reopened.files().open(edited)) {
                List<GitEntry> children = files.entry(prefix).list();
                assertThat(children.get(1).isExecutable()).isTrue();
                assertThat(children.get(1).readBytes()).isEqualTo(bytes("changed"));
                assertThat(children.get(2).readBytes()).isEqualTo(bytes("target"));
                assertThat(children.get(2).objectId().toHex()).isEqualTo(link.name());
            }
        }
    }

    private static void assertContents(NativeGitRepository repository, Map<String, byte[]> expected)
            throws Exception {
        for (Map.Entry<String, byte[]> entry : expected.entrySet()) {
            assertThat(
                            repository
                                    .files()
                                    .<byte[], Exception>read(
                                            repository.ref("main"),
                                            file -> file.entry(entry.getKey()).readBytes()))
                    .isEqualTo(entry.getValue());
        }
    }

    private static void assertContents(NativeGitRepository repository, Map<String, byte[]> expected,
            Map<String, FileMode> modes) throws Exception {
        assertContents(repository, expected);
        try (InMemoryRepository observed = new InMemoryRepository(new DfsRepositoryDescription())) {
            copyPacks(repository, observed);
            try (RevWalk walk = new RevWalk(observed)) {
                RevCommit commit = walk.parseCommit(ObjectId.fromString(repository.refs().get("refs/heads/main")));
                for (String path : expected.keySet()) {
                    try (TreeWalk tree = TreeWalk.forPath(observed, path, commit.getTree())) {
                        assertThat(tree.getFileMode(0)).isEqualTo(modes.getOrDefault(path, FileMode.REGULAR_FILE));
                    }
                }
            }
        }
    }

    private static void copyPacks(NativeGitRepository source, InMemoryRepository destination) throws Exception {
        try (ObjectInserter inserter = destination.newObjectInserter()) {
            source.index().withAccess(access1 -> {
                for (PackMetadata metadata : access1.packs()) {
                    ByteArrayOutputStream exported = new ByteArrayOutputStream();
                    source.writePack(metadata, new OutputStreamBufferedByteOutput(exported));
                    byte[] pack = exported.toByteArray();
                    inserter.newPackParser(new ByteArrayInputStream(pack)).parse(NullProgressMonitor.INSTANCE);
                }
                inserter.flush();
                return null;
            });
        }
    }

    private static void assertGitTreeOrdering(NativeGitRepository source) throws Exception {
        try (InMemoryRepository observed = new InMemoryRepository(new DfsRepositoryDescription())) {
            copyPacks(source, observed);
            try (RevWalk revisions = new RevWalk(observed);
                 TreeWalk trees = new TreeWalk(observed)) {
                RevCommit commit = revisions.parseCommit(ObjectId.fromString(source.refs().get("refs/heads/main")));
                ObjectChecker checker = new ObjectChecker();
                assertThatCode(() -> checker.check(Constants.OBJ_TREE,
                        observed.open(commit.getTree()).getBytes())).doesNotThrowAnyException();
                trees.addTree(commit.getTree());
                while (trees.next()) {
                    if (trees.isSubtree()) {
                        assertThatCode(() -> checker.check(Constants.OBJ_TREE,
                                observed.open(trees.getObjectId(0)).getBytes())).doesNotThrowAnyException();
                        trees.enterSubtree();
                    }
                }
            }
        }
    }

    private static void assertEntry(InMemoryRepository repository, RevCommit commit, String path,
            FileMode mode, ObjectId id) throws Exception {
        try (TreeWalk tree = TreeWalk.forPath(repository, path, commit.getTree())) {
            assertThat(tree).isNotNull();
            assertThat(tree.getFileMode(0)).isEqualTo(mode);
            assertThat(tree.getObjectId(0)).isEqualTo(id);
        }
    }

    private static ObjectId write(NativeGitRepository repository, GitObjectType type, byte[] content) {
        return ObjectId.fromString(repository.writeObject(type, content).toHex());
    }

    private static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }
}
