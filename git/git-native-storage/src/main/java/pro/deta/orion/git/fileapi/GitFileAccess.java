package pro.deta.orion.git.fileapi;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.GitPackWriter;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.GitTreeFormat;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.object.LooseObject;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static pro.deta.orion.git.fileapi.GitFileApiSupport.*;

/**
 * Reads and edits files against a fixed base revision. Commit stores objects and leaves the base and ref intact.
 * Listing includes pending changes. An empty path selects the root. Only commit stores the resulting trees.
 */
public final class GitFileAccess implements AutoCloseable {
    private final VcRevision baseRevision;
    private final GitPackWriter pack;
    private final Map<ObjectId, Map<String, TreeEntry>> trees = new HashMap<>();
    private final GitEntry root = new GitEntry(this, null, "");
    private final TreeEntry rootTree;
    private boolean committed;
    private boolean closed;
    private final Change changes = new Change(root);

    private static final class Change {
        final GitEntry address;
        final Map<String, Change> children = new HashMap<>();
        boolean edited;
        TreeEntry replacement; // Null on an edited node means deletion.

        Change(GitEntry address) {
            this.address = address;
        }
    }

    public static GitFileAccess open(NativeGitRepository repository, VcRevision.ReadTarget target) {
        try {
            VcRevision revision = switch (Objects.requireNonNull(target, "revision")) {
                case VcRevision.Latest latest -> repository.resolve(latest);
                case VcRevision.Stored stored -> stored;
                case VcRevision.Absent absent -> absent;
            };
            GitPackWriter pack = repository.newPack();
            try {
                return new GitFileAccess(pack, revision);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    pack.close();
                } catch (IOException | RuntimeException | Error cleanup) {
                    if (failure != cleanup) failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (GitOperationException failure) {
            throw new IllegalStateException("Cannot open Git revision", failure);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public VcRevision baseRevision() {
        return baseRevision;
    }

    private GitFileAccess(GitPackWriter pack, VcRevision revision) throws IOException {
        this.pack = pack;
        baseRevision = revision;
        if (revision instanceof VcRevision.Stored stored) {
            ObjectId parent = new ObjectId(stored.value());
            rootTree = new TreeEntry(FileMode.TREE, "", rootTreeId(stored, readObject(parent)));
            readTree(rootTree.objectId());
        } else {
            rootTree = new TreeEntry(FileMode.TREE, "", null);
        }
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Git file operation is closed");
    }

    private void requireWritable() {
        requireOpen();
        if (committed) throw new IllegalStateException("Git file operation already committed");
    }

    public GitEntry root() {
        return root;
    }

    public GitEntry entry(String path) {
        return path.isEmpty() ? root : entry(gitPath(path));
    }

    GitEntry entry(Path path) {
        GitEntry address = root;
        for (Path segment : path) {
            address = address.child(segment.toString());
        }
        return address;
    }

    TreeEntry resolve(GitEntry address) throws IOException {
        requireOpen();
        ArrayDeque<String> names = new ArrayDeque<>();
        for (GitEntry node = address; !node.isRoot(); node = node.parent) {
            names.push(node.rawName);
        }
        TreeEntry entry = rootTree;
        Change change = changes;
        for (String name : names) {
            if (entry == null || entry.mode() != FileMode.TREE) return null;
            entry = readTree(entry.objectId()).get(name);
            if (change != null) {
                change = change.children.get(name);
                if (change != null) entry = child(change, entry);
            }
        }
        return entry;
    }

    private TreeEntry child(Change change, TreeEntry stored) throws IOException {
        GitEntry address = change.address;
        boolean edited = change.edited;
        TreeEntry replacement = change.replacement;
        boolean directory = stored != null && stored.mode() == FileMode.TREE;
        if (!change.children.isEmpty()) {
            if (stored != null && !directory && !edited) {
                throw new GitOperationException("Git path is not a directory: " + address.path());
            }
            if (directory && edited && replacement == null) {
                throw new GitOperationException("Git path is a directory: " + address.path());
            }
            Map<String, TreeEntry> original = directory ? readTree(stored.objectId()) : Map.of();
            if ((directory && original.isEmpty()) || hasChildren(original, change.children)) {
                if (replacement != null) {
                    throw new GitOperationException("Git file conflicts with a changed directory: " + address.path());
                }
                return directory ? stored : new TreeEntry(FileMode.TREE, address.rawName, null);
            }
            return replacement;
        }
        if (edited && directory) {
            throw new GitOperationException("Git path is a directory: " + address.path());
        }
        return edited ? replacement : stored;
    }

    private boolean hasChildren(Map<String, TreeEntry> original, Map<String, Change> children) throws IOException {
        if (original.size() > children.size()) return true;
        int removed = 0;
        for (Change changed : children.values()) {
            TreeEntry stored = original.get(changed.address.rawName);
            if (child(changed, stored) != null) return true;
            if (stored != null) removed++;
        }
        return removed < original.size();
    }

    List<GitEntry> list(GitEntry address, TreeEntry directory) throws IOException {
        List<GitEntry> result = new ArrayList<>();
        for (TreeEntry entry : treeEntries(change(address, false), directory)) {
            result.add(new GitEntry(this, address, entry.rawName()));
        }
        return List.copyOf(result);
    }

    <T> T read(GitEntry address, ObjectId id, GitObjectRead<T> reader) throws IOException {
        Objects.requireNonNull(reader, "reader");
        return readObject(id, (type, size, base, input) -> {
            if (type != GitObjectType.BLOB) throw new IOException("File target is not a blob: " + address.path());
            return reader.read(type, size, base, input);
        });
    }

    private void checkEdit(GitEntry address, boolean deleting) {
        requireWritable();
        if (address.isRoot()) throw new IllegalArgumentException("Cannot change the Git root");
        Change current = change(address, false);
        if (current != null && current.edited && (current.replacement == null) != deleting) {
            throw new IllegalArgumentException("Git file is both saved and deleted: " + address.path());
        }
    }

    private Change change(GitEntry address, boolean create) {
        if (address.isRoot()) return changes;
        Change parent = change(address.parent, create);
        if (parent == null) return null;
        return create ? parent.children.computeIfAbsent(address.rawName, ignored -> new Change(address))
                : parent.children.get(address.rawName);
    }

    private void edit(GitEntry address, TreeEntry replacement) {
        Change node = change(address, true);
        node.edited = true;
        node.replacement = replacement;
    }

    void write(GitEntry address, FileMode mode, long size, BufferedByteInputV2 input) throws IOException {
        checkEdit(address, false);
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(input, "input");
        if (mode == FileMode.TREE || mode == FileMode.GITLINK || size < 0) {
            throw new IllegalArgumentException("Invalid file mode or size");
        }
        ObjectId id = pack.add(GitObjectType.BLOB, size, input);
        edit(address, new TreeEntry(mode, address.rawName, id));
    }

    void delete(GitEntry address) {
        checkEdit(address, true);
        edit(address, null);
    }

    public VcRevision.Stored commit(VcChangeDescription description) throws IOException {
        Objects.requireNonNull(description, "description");
        requireWritable();
        if (changes.children.isEmpty() && baseRevision instanceof VcRevision.Stored stored) {
            committed = true;
            return stored;
        }
        ObjectId tree = objectId(changes, rootTree, true);
        ObjectId parent = baseRevision instanceof VcRevision.Stored stored
                ? new ObjectId(stored.value()) : null;
        ObjectId commit = writeCommit(tree, parent, description);
        pack.publish();
        committed = true;
        return new VcRevision.Stored(commit.toHex());
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        trees.clear();
        changes.children.clear();
        try {
            pack.close();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private List<TreeEntry> treeEntries(Change node, TreeEntry tree) throws IOException {
        Map<String, TreeEntry> original = readTree(tree.objectId());
        Map<String, Change> children = node == null ? Map.of() : node.children;
        Map<String, TreeEntry> directory = children.isEmpty() ? original : new HashMap<>(original);
        for (Change changed : children.values()) {
            String name = changed.address.rawName;
            TreeEntry entry = child(changed, original.get(name));
            if (entry == null) directory.remove(name);
            else directory.put(name, entry);
        }
        List<TreeEntry> sorted = new ArrayList<>(directory.values());
        sorted.sort((left, right) -> GitTreeFormat.compare(
                left.rawName(), left.mode(), right.rawName(), right.mode()));
        return sorted;
    }

    ObjectId objectId(GitEntry address, TreeEntry entry, boolean persist) throws IOException {
        if (entry.mode() != FileMode.TREE) return entry.objectId();
        return objectId(change(address, false), entry, persist);
    }

    private ObjectId objectId(Change node, TreeEntry entry, boolean persist) throws IOException {
        if (entry.objectId() != null && (node == null || node.children.isEmpty())) return entry.objectId();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (TreeEntry child : treeEntries(node, entry)) {
            ObjectId id = child.objectId();
            if (child.mode() == FileMode.TREE) {
                id = objectId(node.children.get(child.rawName()), child, persist);
            }
            GitTreeFormat.writeEntry(output, child.mode(), child.rawName(), id);
        }
        byte[] content = output.toByteArray();
        if (persist) return pack.add(GitObjectType.TREE, content);
        return pack.idOf(GitObjectType.TREE, content);
    }

    private Map<String, TreeEntry> readTree(ObjectId treeId) throws IOException {
        if (treeId == null) return Map.of();
        Map<String, TreeEntry> cached = trees.get(treeId);
        if (cached != null) return cached;
        Map<String, TreeEntry> result = readObject(treeId, (type, size, base, input) -> {
            if (type != GitObjectType.TREE) {
                throw new GitOperationException("Tree target is not a tree: " + treeId);
            }
            Map<String, TreeEntry> directory = new HashMap<>();
            try {
                GitTreeFormat.read(treeId, size, input.newInputStream(), (mode, rawName, id) -> {
                    String name = new String(rawName, StandardCharsets.ISO_8859_1);
                    if (directory.putIfAbsent(name, new TreeEntry(mode, name, id)) != null) {
                        throw new GitOperationException("Duplicate tree entry name in " + treeId);
                    }
                });
            } catch (GitOperationException failure) {
                throw failure;
            } catch (IOException failure) {
                throw new GitOperationException(failure.getMessage(), failure);
            }
            return Collections.unmodifiableMap(directory);
        });
        trees.put(treeId, result);
        return result;
    }

    private ObjectId writeCommit(
            ObjectId treeId,
            ObjectId parent,
            VcChangeDescription metadata) throws IOException {
        VcChangeAuthor commitAuthor = metadata.author();
        String identity = commitAuthor.name() + " <" + commitAuthor.email() + "> 0 +0000";
        StringBuilder data = new StringBuilder()
                .append("tree ")
                .append(treeId)
                .append('\n');
        if (parent != null) {
            data.append("parent ").append(parent).append('\n');
        }
        data.append("author ").append(identity).append('\n')
                .append("committer ").append(identity).append('\n')
                .append('\n')
                .append(commitMessage(metadata.message()))
                .append('\n');
        return pack.add(
                GitObjectType.COMMIT,
                data.toString().getBytes(StandardCharsets.UTF_8));
    }

    private LooseObject readObject(ObjectId objectId) throws IOException {
        return readObject(objectId, (type, size, base, input) ->
                new LooseObject(objectId, type, input.newInputStream().readAllBytes()));
    }

    private <T> T readObject(ObjectId objectId, GitObjectRead<T> consumer)
            throws IOException {
        return pack.read(objectId, consumer)
                .orElseThrow(() -> new GitOperationException("Object not found: " + objectId));
    }

    private static String commitMessage(String message) {
        if (message == null || message.isBlank()) {
            return "update files";
        }
        return message;
    }
}
