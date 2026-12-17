package pro.deta.orion.git.parser.v2.data;

public final class GitTreeFormat {
    private GitTreeFormat() {}

    public static boolean isValidName(byte[] bytes, int start, int end) {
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
