package pro.deta.orion.git.fileapi;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.VcResource;
import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.zip.Deflater;
import static pro.deta.orion.git.fileapi.GitFileApiSupport.*;

/**
 * Reads and prepares file changes against a pinned revision. Commit writes objects.
 * Listing includes pending changes. An empty path selects the root. Only commit stores the resulting trees.
 */
public final class GitFileAccess extends VcResource<GitFileAccess>.VcOperation {
    private final NativeGitRepository repository;
    private final GitIndexAccess index;
    private final PackId packId;
    private PackHandle bytes;
    private final GitStorageAccess storage;
    private final Map<ObjectId, Map<String, TreeEntry>> trees = new HashMap<>();
    private final GitEntry root = new GitEntry(this, null, "");
    private final TreeEntry rootTree;
    private boolean committed;
    private boolean closed;
    // A null edit deletes the address. Index changed children by address, never by shared tree ID.
    private final Map<GitEntry, TreeEntry> edits = new HashMap<>();
    private final Map<GitEntry, Set<GitEntry>> changedChildren = new HashMap<>();

    GitFileAccess(GitFileApi resource, GitIndexAccess index, VcRevision revision)
            throws IOException {
        resource.super(revision);
        this.index = index;
        this.packId = index.packId().orElseThrow(() -> new IllegalArgumentException("Pack access required"));
        repository = resource.repository;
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
        if (address.isRoot()) return rootTree;
        TreeEntry parent = resolve(address.parent);
        if (parent == null || parent.mode() != FileMode.TREE) return null;
        return child(address, readTree(parent.objectId()).get(address.rawName));
    }

    private TreeEntry child(GitEntry address, TreeEntry stored) throws IOException {
        boolean edited = edits.containsKey(address);
        TreeEntry replacement = edits.get(address);
        boolean directory = stored != null && stored.mode() == FileMode.TREE;
        Set<GitEntry> children = changedChildren.get(address);
        if (children != null) {
            if (stored != null && !directory && !edited) {
                throw new GitOperationException("Git path is not a directory: " + address.path());
            }
            if (directory && edited && replacement == null) {
                throw new GitOperationException("Git path is a directory: " + address.path());
            }
            Map<String, TreeEntry> original = directory ? readTree(stored.objectId()) : Map.of();
            if ((directory && original.isEmpty()) || hasChildren(original, children)) {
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

    private boolean hasChildren(Map<String, TreeEntry> original, Set<GitEntry> changes) throws IOException {
        if (original.size() > changes.size()) return true;
        int removed = 0;
        for (GitEntry address : changes) {
            TreeEntry stored = original.get(address.rawName);
            if (child(address, stored) != null) return true;
            if (stored != null) removed++;
        }
        return removed < original.size();
    }

    List<GitEntry> list(GitEntry address, TreeEntry directory) throws IOException {
        List<GitEntry> result = new ArrayList<>();
        for (TreeEntry entry : treeEntries(address, directory)) {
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
        if (edits.containsKey(address) && (edits.get(address) == null) != deleting) {
            throw new IllegalArgumentException("Git file is both saved and deleted: " + address.path());
        }
    }

    private void edit(GitEntry address, TreeEntry replacement) {
        edits.put(address, replacement);
        for (GitEntry child = address; !child.isRoot(); child = child.parent) {
            if (!changedChildren.computeIfAbsent(child.parent, ignored -> new HashSet<>()).add(child)) break;
        }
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

    @Override
    protected VcRevision.Stored commitChanges(VcChangeDescription description) throws IOException {
        requireWritable();
        Objects.requireNonNull(description, "description");
        if (edits.isEmpty() && revision() instanceof VcRevision.Stored stored) {
            committed = true;
            return stored;
        }
        ObjectId tree = objectId(root, rootTree, true);
        ObjectId parent = revision() instanceof VcRevision.Stored stored ? new ObjectId(stored.value()) : null;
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
        edits.clear();
        changedChildren.clear();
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

    private List<TreeEntry> treeEntries(GitEntry address, TreeEntry tree) throws IOException {
        Map<String, TreeEntry> original = readTree(tree.objectId());
        Set<GitEntry> changes = changedChildren.getOrDefault(address, Set.of());
        Map<String, TreeEntry> directory = changes.isEmpty() ? original : new HashMap<>(original);
        for (GitEntry changed : changes) {
            TreeEntry entry = child(changed, original.get(changed.rawName));
            if (entry == null) directory.remove(changed.rawName);
            else directory.put(changed.rawName, entry);
        }
        List<TreeEntry> sorted = new ArrayList<>(directory.values());
        sorted.sort(Comparator.comparing(GitFileAccess::treeSortName));
        return sorted;
    }

    ObjectId objectId(GitEntry address, TreeEntry entry, boolean persist) throws IOException {
        if (entry.mode() != FileMode.TREE || (entry.objectId() != null && !changedChildren.containsKey(address))) {
            return entry.objectId();
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (TreeEntry child : treeEntries(address, entry)) {
            ObjectId id = child.objectId();
            if (child.mode() == FileMode.TREE) {
                id = objectId(new GitEntry(this, address, child.rawName()), child, persist);
            }
            writeTreeEntry(output, child.mode(), child.rawName(), id);
        }
        byte[] content = output.toByteArray();
        if (persist) return writeObject(GitObjectType.TREE, content);
        return new ObjectId(objectHash(GitObjectType.TREE, content.length).digest(content));
    }

    private Map<String, TreeEntry> readTree(ObjectId treeId) throws IOException {
        if (treeId == null) return Map.of();
        Map<String, TreeEntry> cached = trees.get(treeId);
        if (cached != null) return cached;
        Map<String, TreeEntry> directory = new HashMap<>();
        byte[] data = readObject(treeId, (type, size, base, input) -> {
            if (type != GitObjectType.TREE) {
                throw new GitOperationException("Tree target is not a tree: " + treeId);
            }
            if (size < 0 || size > Integer.MAX_VALUE - 8) {
                throw new GitOperationException("Unsupported tree size " + size + " for " + treeId);
            }
            return input.readBytes(Math.toIntExact(size));
        });
        for (int offset = 0; offset < data.length;) {
            ParsedTreeEntry parsed = parseTreeEntry(treeId, data, offset);
            if (directory.putIfAbsent(parsed.entry().rawName(), parsed.entry()) != null) {
                throw new GitOperationException("Duplicate tree entry name in " + treeId);
            }
            offset = parsed.nextOffset();
        }
        Map<String, TreeEntry> result = Collections.unmodifiableMap(directory);
        trees.put(treeId, result);
        return result;
    }

    private static String treeSortName(TreeEntry entry) {
        return entry.mode() == FileMode.TREE ? entry.rawName() + "/" : entry.rawName();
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

    private static void writeTreeEntry(
            ByteArrayOutputStream output,
            FileMode mode,
            String name,
            ObjectId objectId) {
        output.writeBytes((Integer.toOctalString(mode.code()) + " " + name + "\0")
                .getBytes(StandardCharsets.ISO_8859_1));
        output.writeBytes(objectId.toBytes());
    }

    private static String commitMessage(String message) {
        if (message == null || message.isBlank()) {
            return "update files";
        }
        return message;
    }
}
