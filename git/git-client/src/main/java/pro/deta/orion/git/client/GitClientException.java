package pro.deta.orion.git.client;

import java.io.IOException;

public final class GitClientException extends IOException {
    private final GitClientFailure failure;

    GitClientException(GitClientFailure failure) {
        super(failure.message(), failure.cause());
        this.failure = failure;
    }

    public GitClientFailure failure() {
        return failure;
    }
}
