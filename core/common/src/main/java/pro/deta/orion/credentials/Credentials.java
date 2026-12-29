package pro.deta.orion.credentials;

import java.io.IOException;
import java.net.URI;
import java.util.Arrays;
import java.util.Objects;

public abstract sealed class Credentials implements AutoCloseable
        permits Credentials.Anonymous, HttpCredentials, SshCredentials {
    @FunctionalInterface
    public interface Source<T> {
        // Return a fresh character array for each request. The caller clears it after use.
        T get() throws Exception;
    }

    private final Source<char[]> source;
    private boolean closed;

    Credentials(Source<char[]> source) {
        this.source = source;
    }

    public static Credentials none() {
        return new Anonymous();
    }

    public static final class Anonymous extends Credentials {
        private Anonymous() { super(null); }

        @Override
        public boolean supports(URI uri) { return true; }
    }

    public final void validate(URI uri) {
        requireOpen();
        if (!supports(Objects.requireNonNull(uri))) {
            throw new IllegalArgumentException(getClass().getSimpleName() + " does not support this address");
        }
    }

    public abstract boolean supports(URI uri);

    final synchronized void requireOpen() {
        if (closed) throw new IllegalStateException("Credentials are closed");
    }

    static <T> T resolve(Source<T> source) throws IOException {
        try {
            return Objects.requireNonNull(source.get());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException("Credential resolution interrupted", failure);
        } catch (Exception failure) {
            throw new IOException("Cannot resolve credentials", failure);
        }
    }

    final char[] copyCharacters(boolean allowEmpty) throws IOException {
        synchronized (this) {
            requireOpen();
            if (source instanceof Owned owned) return owned.get();
        }
        char[] value = resolve(source);
        if (!allowEmpty && value.length == 0) throw new IOException("Missing credential");
        return value;
    }

    static final class Owned implements Source<char[]> {
        private final char[] value;

        Owned(char[] value, boolean allowEmpty) {
            if (!allowEmpty && value.length == 0) throw new IllegalArgumentException("Missing credential");
            this.value = value.clone();
        }

        @Override
        public char[] get() { return value.clone(); }
    }

    @Override
    public final synchronized void close() {
        if (source instanceof Owned owned) Arrays.fill(owned.value, '\0');
        closed = true;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Credentials that && getClass() == that.getClass()
                && Objects.equals(source, that.source);
    }

    @Override
    public int hashCode() { return Objects.hash(getClass(), source); }
}
