package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.nativestorage.GitOperationException;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.net.io.BufferedByteInputV2;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A live address in one operation. Display names may coincide for different raw Git names.
 * Each call to {@link #path()} builds the display path from the parent chain without caching it.
 * Navigation validates text immediately but does not check existence. Invalid names, root edits
 * and conflicting save/delete arguments throw IllegalArgumentException. Data access after close
 * and edits after commit throw IllegalStateException. Missing entries and type mismatches are
 * reported through IOException. An implicit write resolves the current mode immediately.
 * Explicit writes and deletions can be staged before checking the original tree, so structural
 * conflicts may surface during lookup, listing or commit. Deleting a missing file is harmless.
 */
public final class GitEntry {
    private final GitFileAccess files;
    final GitEntry parent;
    final String rawName;

    GitEntry(GitFileAccess files, GitEntry parent, String rawName) {
        this.files = files;
        this.parent = parent;
        this.rawName = rawName;
    }

    public Optional<GitEntry> parent() {
        return Optional.ofNullable(parent);
    }

    public boolean isRoot() {
        return parent == null;
    }

    public GitEntry child(String name) {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                || name.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid Git child name: " + name);
        }
        try {
            String raw = StandardCharsets.ISO_8859_1.decode(
                    StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(name))).toString();
            return new GitEntry(files, this, raw);
        } catch (CharacterCodingException failure) {
            throw new IllegalArgumentException("Invalid UTF-16 in Git child name", failure);
        }
    }

    public String name() {
        return new String(rawName.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }

    public String path() {
        return isRoot() || parent.isRoot() ? name() : parent.path() + "/" + name();
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof GitEntry entry && files == entry.files
                && rawName.equals(entry.rawName) && Objects.equals(parent, entry.parent);
    }

    @Override
    public int hashCode() {
        return 31 * (isRoot() ? files.hashCode() : parent.hashCode()) + rawName.hashCode();
    }

    public boolean exists() throws IOException {
        return files.resolve(this) != null;
    }

    private TreeEntry required() throws IOException {
        TreeEntry entry = files.resolve(this);
        if (entry == null) throw new GitRepositoryFileNotFoundException("File not found: " + path());
        return entry;
    }

    TreeEntry fileOrNull() throws IOException {
        TreeEntry entry = files.resolve(this);
        if (entry != null && (entry.mode() == FileMode.TREE || entry.mode() == FileMode.GITLINK)) {
            throw new GitOperationException("Path is not a file: " + path());
        }
        return entry;
    }

    public FileMode mode() throws IOException {
        return required().mode();
    }

    public ObjectId objectId() throws IOException {
        return files.objectId(this, required(), false);
    }

    public boolean isFile() throws IOException {
        FileMode mode = mode();
        return mode == FileMode.REGULAR_FILE || mode == FileMode.EXECUTABLE_FILE;
    }

    public boolean isExecutable() throws IOException {
        return mode() == FileMode.EXECUTABLE_FILE;
    }

    public boolean isSymlink() throws IOException {
        return mode() == FileMode.SYMLINK;
    }

    public boolean isDirectory() throws IOException {
        return mode() == FileMode.TREE;
    }

    public boolean isSubmodule() throws IOException {
        return mode() == FileMode.GITLINK;
    }

    public List<GitEntry> list() throws IOException {
        TreeEntry entry = required();
        if (entry.mode() != FileMode.TREE) {
            throw new GitOperationException("Git path is not a directory: " + path());
        }
        return files.list(this, entry);
    }

    public byte[] readBytes() throws IOException {
        return read((type, size, base, input) -> input.newInputStream().readAllBytes());
    }

    public <T> T read(GitObjectRead<T> reader) throws IOException {
        TreeEntry entry = fileOrNull();
        if (entry == null) throw new GitRepositoryFileNotFoundException("File not found: " + path());
        return files.read(this, entry.objectId(), reader);
    }

    public void write(byte[] content) throws IOException {
        writeImplicit(files.resolve(this), content);
    }

    void writeImplicit(TreeEntry entry, byte[] content) throws IOException {
        FileMode mode = entry == null ? FileMode.REGULAR_FILE : entry.mode();
        if (mode == FileMode.SYMLINK || mode == FileMode.GITLINK) {
            throw new GitOperationException("Explicit mode required for " + mode + ": " + path());
        }
        if (mode == FileMode.TREE && !isRoot()) {
            throw new GitOperationException("Git path is a directory: " + path());
        }
        write(mode, content);
    }

    public void write(FileMode mode, byte[] content) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(content))) {
            write(mode, content.length, input);
        }
    }

    public void write(FileMode mode, long size, BufferedByteInputV2 input) throws IOException {
        files.write(this, mode, size, input);
    }

    public void delete() throws IOException {
        files.delete(this);
    }
}
