package pro.deta.orion.git.parser.v2.data;

import pro.deta.orion.git.parser.v2.id.ObjectId;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads one tree without closing the stream. Each complete entry owns its raw name bytes.
 * Comparison and writing use ISO-8859-1 strings to represent those bytes one-to-one.
 */
public final class GitTreeFormat {
    private GitTreeFormat() {}

    public static int compare(String left, FileMode leftMode, String right, FileMode rightMode) {
        int common = Math.min(left.length(), right.length());
        for (int i = 0; i < common; i++) {
            int difference = left.charAt(i) - right.charAt(i);
            if (difference != 0) return difference;
        }
        return nextByte(left, leftMode, common) - nextByte(right, rightMode, common);
    }

    private static int nextByte(String name, FileMode mode, int position) {
        if (position < name.length()) return name.charAt(position);
        return mode == FileMode.TREE ? '/' : 0;
    }

    public static void writeEntry(ByteArrayOutputStream output, FileMode mode, String rawName, ObjectId id) {
        byte[] name = new byte[rawName.length()];
        for (int i = 0; i < name.length; i++) {
            char value = rawName.charAt(i);
            if (value > 255) throw new IllegalArgumentException("Tree name must contain only raw bytes");
            name[i] = (byte) value;
        }
        if (!isValidName(name, 0, name.length)) {
            throw new IllegalArgumentException("Invalid tree entry name");
        }
        output.writeBytes(Integer.toOctalString(mode.code()).getBytes(StandardCharsets.US_ASCII));
        output.write(' ');
        output.writeBytes(name);
        output.write(0);
        output.writeBytes(id.toBytes());
    }

    @FunctionalInterface
    public interface EntryConsumer {
        void accept(FileMode mode, byte[] rawName, ObjectId id) throws IOException;
    }

    public static void read(ObjectId treeId, long size, InputStream input, EntryConsumer consumer)
            throws IOException {
        if (size < 0) {
            throw new IOException("Invalid tree size " + size + " for " + treeId);
        }
        byte[] id = new byte[treeId.byteLength()];
        ByteArrayOutputStream name = new ByteArrayOutputStream();
        long remaining = size;
        while (remaining > 0) {
            FileMode mode;
            byte[] rawName;
            try {
                int value = 0;
                int next;
                while ((next = readByte(input, remaining--)) != ' ') {
                    value = FileMode.appendTreeDigit(value, next);
                }
                mode = FileMode.fromTreeMode(value);
                name.reset();
                while ((next = readByte(input, remaining--)) != 0) {
                    name.write(next);
                }
                if (remaining < id.length || input.readNBytes(id, 0, id.length) != id.length) {
                    throw new IOException("Malformed tree entry object id");
                }
                remaining -= id.length;
                rawName = name.toByteArray();
                if (!isValidName(rawName, 0, rawName.length)) {
                    throw new IOException("Invalid tree entry name");
                }
            } catch (IllegalArgumentException failure) {
                throw new IOException("Malformed tree entry mode in " + treeId, failure);
            } catch (IOException failure) {
                throw new IOException("Cannot read tree " + treeId + " (" + size + " bytes): "
                        + failure.getMessage(), failure);
            }
            consumer.accept(mode, rawName, new ObjectId(id));
        }
    }

    private static int readByte(InputStream input, long remaining) throws IOException {
        int value = remaining > 0 ? input.read() : -1;
        if (value < 0) {
            throw new IOException("Malformed tree entry");
        }
        return value;
    }

    static boolean isValidName(byte[] bytes, int start, int end) {
        int length = end - start;
        if (length <= 0) {
            return false;
        }
        if (bytes[start] == '.' && (length == 1 || length == 2 && bytes[start + 1] == '.')) {
            return false;
        }
        for (int i = start; i < end; i++) {
            if (bytes[i] == 0 || bytes[i] == '/') {
                return false;
            }
        }
        return true;
    }
}
