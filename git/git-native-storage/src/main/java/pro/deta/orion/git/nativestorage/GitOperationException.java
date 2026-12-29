package pro.deta.orion.git.nativestorage;

import java.io.IOException;

public class GitOperationException extends IOException {
    public GitOperationException(String message) {
        super(message);
    }

    public GitOperationException(String message, Throwable cause) {
        super(message, cause);
    }
}
