package pro.deta.orion.git.fileapi;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.GitTreeFormat;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.object.LooseObject;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.git.parser.v2.read.ResolvedGitObjectRead;
import pro.deta.orion.git.parser.v2.storage.shared.PackHandle;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.Deflater;
import static pro.deta.orion.git.fileapi.GitFileApiSupport.*;

/**
 * Reads and edits files against a fixed base revision. Commit stores objects and leaves the base and ref intact.
 * Listing includes pending changes. An empty path selects the root. Only commit stores the resulting trees.
 */
public final class GitFileAccess implements AutoCloseable {
    private final NativeGitRepository repository;
    private final VcRevision baseRevision;
    private final GitIndexAccess index;
    private final PackId packId;
    private PackHandle bytes;
    private final GitStorageAccess storage;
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
                case VcRevision.Latest latest -> repository.index().resolve(latest);
                case VcRevision.Stored stored -> stored;
                case VcRevision.Absent absent -> absent;
            };
            GitIndexAccess index = repository.index().createAccess(Optional.of(PackId.create()));
            try {
                return new GitFileAccess(repository, index, revision);
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    index.discard();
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

    GitFileAccess(NativeGitRepository repository, GitIndexAccess index, VcRevision revision)
            throws IOException {
        this.repository = repository;
        baseRevision = Objects.requireNonNull(revision, "revision");
        this.index = index;
        this.packId = index.packId().orElseThrow(() -> new IllegalArgumentException("Pack access required"));
        storage = repository.storage().createAccess();
        try {
            if (revision instanceof VcRevision.Stored stored) {
                ObjectId parent = new ObjectId(stored.value());
                rootTree = new TreeEntry(FileMode.TREE, "", rootTreeId(stored, readObject(parent)));
                readTree(rootTree.objectId());
            } else {
                rootTree = new TreeEntry(FileMode.TREE, "", null);
            }
        } catch (IOException | RuntimeException | Error failure) {
            try {
                storage.discard();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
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
        ObjectId id = writeObject(GitObjectType.BLOB, size, input);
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
        bytes.flush();
        List<IndexedObject> indexed = index.objects(packId);
        PackMetadata pack;
        try (PackWriter writer = new PackWriter(
                new OutputStreamBufferedByteOutput(OutputStream.nullOutputStream()), indexed.size())) {
            writer.writeObjects(storage, indexed);
            pack = new PackMetadata(packId, writer.finish(), packId.toString(), indexed.size(), writer.size());
        }
        storage.apply();
        index.publishIndex(pack);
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
            Throwable primary = null;
            try {
                storage.discard();
            } catch (IOException | RuntimeException | Error failure) {
                primary = failure;
                throw failure;
            } finally {
                try {
                    index.discard();
                } catch (IOException | RuntimeException | Error cleanup) {
                    if (primary == null) throw cleanup;
                    if (primary != cleanup) primary.addSuppressed(cleanup);
                }
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private ObjectId writeObject(GitObjectType type, byte[] content) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(content))) {
            return writeObject(type, content.length, input);
        }
    }

    private MessageDigest objectHash(GitObjectType type, long size) {
        MessageDigest hash = repository.hashAlgorithm().newDigest();
        hash.update((type.name().toLowerCase(Locale.ROOT) + " " + size + "\0")
                .getBytes(StandardCharsets.US_ASCII));
        return hash;
    }

    private ObjectId writeObject(GitObjectType type, long size, BufferedByteInputV2 input) throws IOException {
        MessageDigest hash = objectHash(type, size);
        if (bytes == null) {
            bytes = storage.newPack(packId);
            bytes.write(0, ByteBuffer.allocate(8).putInt(0x4f52504b).putInt(1).flip());
        }
        long start = bytes.size();
        Deflater deflater = new Deflater();
        byte[] compressed = new byte[8192];
        try {
            long remaining = size;
            while (remaining > 0) {
                ByteBuffer source = input.buffer();
                if (source == null) {
                    throw new EOFException("File content is shorter than declared size");
                }
                int count = (int) Math.min(remaining, source.remaining());
                ByteBuffer part = source.slice(source.position(), count);
                hash.update(part.duplicate());
                deflater.setInput(part);
                while (!deflater.needsInput()) {
                    int length = deflater.deflate(compressed);
                    bytes.write(bytes.size(), ByteBuffer.wrap(compressed, 0, length));
                }
                source.position(source.position() + count);
                remaining -= count;
            }
            deflater.finish();
            while (!deflater.finished()) {
                int length = deflater.deflate(compressed);
                bytes.write(bytes.size(), ByteBuffer.wrap(compressed, 0, length));
            }
            ObjectId id = new ObjectId(hash.digest());
            if (index.findObject(packId, id).isPresent() || !index.locations(id).isEmpty()) {
                bytes.truncate(start);
            } else {
                index.addObject(new IndexedObject(packId, id, type, size, start, bytes.size() - start, Optional.empty()));
            }
            return id;
        } finally {
            deflater.end();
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
        if (persist) return writeObject(GitObjectType.TREE, content);
        return new ObjectId(objectHash(GitObjectType.TREE, content.length).digest(content));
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
        return writeObject(
                GitObjectType.COMMIT,
                data.toString().getBytes(StandardCharsets.UTF_8));
    }

    private LooseObject readObject(ObjectId objectId) throws IOException {
        return readObject(objectId, (type, size, base, input) ->
                new LooseObject(objectId, type, input.newInputStream().readAllBytes()));
    }

    private <T> T readObject(ObjectId objectId, GitObjectRead<T> consumer)
            throws IOException {
        ResolvedGitObjectRead<T> reader = new ResolvedGitObjectRead<>(storage, index,
                Optional.of(packId), consumer);
        Optional<IndexedObject> pendingObject = index.findObject(packId, objectId);
        if (pendingObject.isPresent()) {
            return GitObjectRead.read(storage, pendingObject.orElseThrow(), reader);
        }
        return GitObjectRead.read(storage, index, objectId, reader)
                .orElseThrow(() -> new GitOperationException("Object not found: " + objectId));
    }

    private static String commitMessage(String message) {
        if (message == null || message.isBlank()) {
            return "update files";
        }
        return message;
    }
}
