package pro.deta.orion.git.parser.v2.data;

/**
 * Canonical modes for writing Git trees. Historical octal spellings, including leading zeroes,
 * are accepted when reading. Orion restricts the value to 16 bits and four known object types.
 * A reachable tree with an unknown type or excess high bits prevents ref publication on import.
 */
public enum FileMode {
    REGULAR_FILE(0100644),
    EXECUTABLE_FILE(0100755),
    SYMLINK(0120000),
    TREE(0040000),
    GITLINK(0160000);

    private final int code;

    FileMode(int code) {
        this.code = code;
    }

    public int code() {
        return code;
    }

    public static FileMode fromTreeMode(byte[] bytes, int start, int end) {
        int mode = 0;
        for (int i = start; i < end; i++) {
            mode = appendTreeDigit(mode, bytes[i]);
        }
        return fromTreeMode(mode);
    }

    public static int appendTreeDigit(int mode, int digit) {
        if (digit < '0' || digit > '7' || mode > (0177777 >>> 3)) {
            throw new IllegalArgumentException("Invalid tree mode");
        }
        return (mode << 3) | (digit - '0');
    }

    public static FileMode fromTreeMode(int mode) {
        return switch (mode >>> 12) {
            case 004 -> TREE;
            case 010 -> (mode & 0100) == 0 ? REGULAR_FILE : EXECUTABLE_FILE;
            case 012 -> SYMLINK;
            case 016 -> GITLINK;
            default -> throw new IllegalArgumentException("Unsupported tree mode: " + Integer.toOctalString(mode));
        };
    }

    public static FileMode fromCode(int code) {
        for (FileMode mode : values()) {
            if (mode.code == code) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unsupported Git file mode: " + Integer.toOctalString(code));
    }
}
