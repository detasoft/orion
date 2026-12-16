package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.parser.v2.data.FileMode;
import pro.deta.orion.git.parser.v2.id.ObjectId;

/** A tree row keyed by original name bytes. A new directory has no stored object ID. */
record TreeEntry(FileMode mode, String rawName, ObjectId objectId) {}
