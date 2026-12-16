package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.id.ObjectId;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** A direct child of a Git tree. The raw name preserves one character per original Git path byte. */
public record TreeEntry(FileMode mode, String rawName, ObjectId objectId) {
    public TreeEntry {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(rawName, "rawName");
        Objects.requireNonNull(objectId, "objectId");
    }

    public String name() {
        return new String(rawName.getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
    }
}
