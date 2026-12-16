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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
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
    private Map<String, TreeEntry> rootEntries;
    private boolean committed;
    private boolean closed;
    private final Set<String> deleted = new HashSet<>();
    private final Map<String, TreeEntry> entries = new HashMap<>();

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
                rootEntries = readTree(rootTreeId(parent, readObject(parent)));
            } else {
                rootEntries = Map.of();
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

    public boolean exists(String path) throws IOException {
        requireOpen();
        if (path.isEmpty()) return true;
        String normalized = gitPath(path);
        if (entries.containsKey(normalized) || hasDescendant(entries.keySet(), normalized)) return true;
        TreeEntry entry = storedEntry(normalized);
        if (entry == null) return false;
        if (entry.mode() != FileMode.TREE || !hasDescendant(deleted, normalized)) return true;
        return !treeEntries(normalized + "/", readTree(entry.objectId()), deleted, false).isEmpty();
    }

    private static boolean hasDescendant(Set<String> paths, String parent) {
        String prefix = parent + "/";
        for (String path : paths) {
            if (path.startsWith(prefix)) return true;
        }
        return false;
    }

    private TreeEntry storedEntry(String path) throws IOException {
        if (deleted.contains(path)) return null;
        Map<String, TreeEntry> directory = rootEntries;
        int start = 0;
        for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', start)) {
            String ancestor = path.substring(0, slash);
            if (deleted.contains(ancestor) || entries.containsKey(ancestor)) return null;
            TreeEntry entry = directory.get(treeNameKey(path.substring(start, slash)));
            if (entry == null || entry.mode() != FileMode.TREE) return null;
            directory = readTree(entry.objectId());
            start = slash + 1;
        }
        return directory.get(treeNameKey(path.substring(start)));
    }

    private TreeEntry fileEntry(String path) throws IOException {
        TreeEntry entry = fileEntryOrNull(path);
        if (entry == null) throw new GitRepositoryFileNotFoundException("File not found: " + path);
        return entry;
    }

    TreeEntry fileEntryOrNull(String path) throws IOException {
        requireOpen();
        String normalized = gitPath(path);
        TreeEntry pending = entries.get(normalized);
        if (pending != null) return pending;
        if (hasDescendant(entries.keySet(), normalized)) {
            throw new GitOperationException("Path is not a file: " + normalized);
        }
        TreeEntry entry = storedEntry(normalized);
        if (entry != null && (entry.mode() == FileMode.TREE || entry.mode() == FileMode.GITLINK)) {
            throw new GitOperationException("Path is not a file: " + normalized);
        }
        return entry;
    }

    public List<TreeEntry> list(String path) throws IOException {
        requireOpen();
        String directory = path.isEmpty() ? "" : gitPath(path);
        Map<String, TreeEntry> children = rootEntries;
        String prefix = "";
        boolean emptyStoredTree = false;
        if (!directory.isEmpty()) {
            for (String segment : directory.split("/")) {
                String current = prefix + segment;
                TreeEntry entry = deleted.contains(current) ? null : children.get(treeNameKey(segment));
                if (entries.containsKey(current) || (entry != null && entry.mode() != FileMode.TREE)) {
                    throw new GitOperationException("Git path is not a directory: " + current);
                }
                children = entry == null ? Map.of() : readTree(entry.objectId());
                emptyStoredTree = entry != null && children.isEmpty();
                prefix = current + "/";
            }
        }
        List<TreeEntry> result = treeEntries(prefix, children, changedPaths(), false);
        if (result.isEmpty() && !directory.isEmpty() && !emptyStoredTree) {
            throw new GitRepositoryFileNotFoundException("Directory not found: " + directory);
        }
        return List.copyOf(result);
    }

    private Set<String> changedPaths() {
        Set<String> paths = new HashSet<>(entries.keySet());
        paths.addAll(deleted);
        return paths;
    }

    public ObjectId objectId(String path) throws IOException {
        return fileEntry(path).objectId();
    }

    public byte[] readBytes(String path) throws IOException {
        return readFile(path, (type, size, base, input) -> input.newInputStream().readAllBytes());
    }

    public <T> T readFile(String path, GitObjectRead<T> reader) throws IOException {
        Objects.requireNonNull(reader, "reader");
        TreeEntry entry = fileEntry(path);
        return readObject(entry.objectId(), (type, size, base, input) -> {
            if (type != GitObjectType.BLOB) throw new IOException("File target is not a blob: " + path);
            return reader.read(type, size, base, input);
        });
    }

    public void write(String path, FileMode mode, long size, BufferedByteInputV2 input) throws IOException {
        requireWritable();
        String normalized = gitPath(path);
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(input, "input");
        if (mode == FileMode.TREE || mode == FileMode.GITLINK || size < 0) {
            throw new IllegalArgumentException("Invalid file mode or size");
        }
        if (deleted.contains(normalized)) {
            throw new IllegalArgumentException("Git file is both saved and deleted: " + normalized);
        }
        ObjectId id = writeObject(GitObjectType.BLOB, size, input);
        String name = treeNameKey(normalized.substring(normalized.lastIndexOf('/') + 1));
        entries.put(normalized, new TreeEntry(mode, name, id));
    }

    public void write(String path, byte[] content) throws IOException {
        write(path, FileMode.REGULAR_FILE, content);
    }

    public void write(String path, FileMode mode, byte[] content) throws IOException {
        Objects.requireNonNull(content, "content");
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(content))) {
            write(path, mode, content.length, input);
        }
    }

    public void delete(String path) throws IOException {
        requireWritable();
        String normalized = gitPath(path);
        if (entries.containsKey(normalized)) {
            throw new IllegalArgumentException("Git file is both saved and deleted: " + normalized);
        }
        deleted.add(normalized);
    }

    @Override
    protected VcRevision.Stored commitChanges(VcChangeDescription description) throws IOException {
        requireWritable();
        Objects.requireNonNull(description, "description");
        if (entries.isEmpty() && deleted.isEmpty() && revision() instanceof VcRevision.Stored stored) {
            committed = true;
            return stored;
        }
        ObjectId tree = treeId(treeEntries("", rootEntries, changedPaths(), true), true);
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
        rootEntries = Map.of();
        trees.clear();
        deleted.clear();
        entries.clear();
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

    private List<TreeEntry> treeEntries(String prefix, Map<String, TreeEntry> original,
                                        Set<String> changedPaths, boolean persist) throws IOException {
        Map<String, TreeEntry> directory = new HashMap<>(original);
        Set<String> changedNames = new HashSet<>();
        for (String path : changedPaths) {
            if (!path.startsWith(prefix)) {
                continue;
            }
            String relative = path.substring(prefix.length());
            int slash = relative.indexOf('/');
            changedNames.add(slash < 0 ? relative : relative.substring(0, slash));
        }
        for (String name : changedNames) {
            String path = prefix + name;
            String nameKey = treeNameKey(name);
            TreeEntry replacement = entries.get(path);
            boolean remove = deleted.contains(path);
            TreeEntry previous = directory.get(nameKey);
            if (hasDescendant(changedPaths, path)) {
                if (replacement != null && (previous == null || previous.mode() != FileMode.TREE)) {
                    throw new IOException("Git file conflicts with a changed directory: " + path);
                }
                if (previous != null && previous.mode() == FileMode.TREE && remove) {
                    throw new IOException("Git path is a directory: " + path);
                }
                if (previous != null && previous.mode() != FileMode.TREE && !remove) {
                    throw new IOException("Git path is not a directory: " + path);
                }
                ObjectId previousChild = previous != null && previous.mode() == FileMode.TREE
                        ? previous.objectId() : null;
                List<TreeEntry> updated = treeEntries(
                        path + "/", readTree(previousChild), changedPaths, persist);
                if (replacement != null) {
                    if (!updated.isEmpty()) {
                        throw new IOException("Git file conflicts with a changed directory: " + path);
                    }
                    directory.put(nameKey, replacement);
                } else if (!updated.isEmpty()) {
                    directory.put(nameKey, new TreeEntry(FileMode.TREE, nameKey, treeId(updated, persist)));
                } else {
                    directory.remove(nameKey);
                }
            } else if (replacement != null) {
                if (previous != null && previous.mode() == FileMode.TREE) {
                    throw new IOException("Git path is a directory: " + path);
                }
                directory.put(nameKey, replacement);
            } else if (remove) {
                if (previous != null && previous.mode() == FileMode.TREE) {
                    throw new IOException("Git path is a directory: " + path);
                }
                directory.remove(nameKey);
            }
        }
        List<TreeEntry> sorted = new ArrayList<>(directory.values());
        sorted.sort(Comparator.comparing(GitFileAccess::treeSortName));
        return sorted;
    }

    private ObjectId treeId(List<TreeEntry> sorted, boolean persist) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (TreeEntry entry : sorted) {
            writeTreeEntry(output, entry.mode(), entry.rawName(), entry.objectId());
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
        Map<String, TreeEntry> result = Map.copyOf(directory);
        trees.put(treeId, result);
        return result;
    }

    private static String treeNameKey(String name) {
        return new String(name.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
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
