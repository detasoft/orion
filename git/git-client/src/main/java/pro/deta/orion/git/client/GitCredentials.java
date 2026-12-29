package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

public abstract sealed class GitCredentials implements AutoCloseable
        permits GitCredentials.Anonymous, HttpGitCredentials, SshGitCredentials {
    @FunctionalInterface
    public interface Source<T> {
        // Called once per exchange. The transport clears returned character arrays and borrows key pairs.
        T get() throws Exception;
    }

    static final class Anonymous extends GitCredentials {
        private Anonymous() {
            super(GitCredentialKind.NONE, "", null);
        }

        @Override
        void checkAddress(URI uri) throws GitClientTransportException {
            GitTransportScheme.from(uri);
        }
    }

    private final GitCredentialKind kind;
    private final String username;
    private final Source<char[]> source;
    private boolean closed;

    GitCredentials(GitCredentialKind kind, String username, Source<char[]> source) {
        this.kind = kind;
        this.username = Objects.requireNonNull(username);
        this.source = source;
    }

    public static GitCredentials none() {
        return new Anonymous();
    }

    public final GitCredentialKind kind() { return kind; }
    public final String username() { return username; }
    public Set<String> knownHosts() { return Set.of(); }

    public final void validate(URI uri) {
        requireOpen();
        try {
            checkAddress(uri);
        } catch (GitClientTransportException failure) {
            throw new IllegalArgumentException(failure.getMessage(), failure);
        }
    }

    abstract void checkAddress(URI uri) throws GitClientTransportException;

    final void validateFor(URI uri) throws GitClientTransportException {
        requireOpen();
        try {
            checkAddress(uri);
        } catch (IllegalArgumentException failure) {
            throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                    failure.getMessage(), failure);
        }
    }

    final synchronized void requireOpen() {
        if (closed) throw new IllegalStateException("Git credentials are closed");
    }

    static <T> T resolve(Source<T> source) throws GitClientTransportException {
        try {
            return Objects.requireNonNull(source.get());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new GitClientTransportException(GitClientFailure.Kind.CANCELLED, true,
                    "Git credential resolution interrupted", failure);
        } catch (Exception failure) {
            throw new GitClientTransportException(GitClientFailure.Kind.AUTHENTICATION_FAILED, false,
                    "Cannot resolve Git credentials", failure);
        }
    }

    final synchronized char[] copyCharacters() throws GitClientTransportException {
        requireOpen();
        if (source == null) return new char[0];
        char[] value = resolve(source);
        if (value.length == 0 && (kind != GitCredentialKind.PASSWORD || this instanceof GitHubGitCredentials)) {
            throw new GitClientTransportException(GitClientFailure.Kind.AUTHENTICATION_FAILED, false,
                    "Missing Git credential");
        }
        return value;
    }

    static final class Owned implements Source<char[]> {
        private final char[] value;

        Owned(char[] value, boolean allowEmpty) {
            if (!allowEmpty && value.length == 0) throw new IllegalArgumentException("Missing Git credential");
            this.value = value.clone();
        }

        @Override
        public char[] get() { return value.clone(); }

        void clear() { Arrays.fill(value, '\0'); }
    }

    @Override
    public final synchronized void close() {
        if (source instanceof Owned owned) owned.clear();
        closed = true;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof GitCredentials that && getClass() == that.getClass()
                && kind == that.kind && username.equals(that.username) && Objects.equals(source, that.source);
    }

    @Override
    public int hashCode() { return Objects.hash(getClass(), kind, username, source); }
}
