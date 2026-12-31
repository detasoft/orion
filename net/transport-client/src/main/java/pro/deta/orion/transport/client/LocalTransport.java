package pro.deta.orion.transport.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Runs commands as local processes. */
public final class LocalTransport implements Transport, CommandTransport {
    LocalTransport() {}

    @Override
    public TransportConnection exec(List<String> argv) throws TransportException {
        if (argv.isEmpty()) {
            throw new IllegalArgumentException("Command must not be empty");
        }
        try {
            return new LocalCommand(new ProcessBuilder(List.copyOf(argv))
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start());
        } catch (IOException failure) {
            throw new TransportException(TransportException.Kind.UNAVAILABLE, "Cannot start local command", failure);
        }
    }

    private record LocalCommand(Process process) implements TransportConnection {
        @Override
        public OutputStream output() { return process.getOutputStream(); }

        @Override
        public InputStream input() { return process.getInputStream(); }

        /** Closes both streams, then stops the process, forcibly if it is still running after a second. */
        @Override
        public void close() throws IOException {
            IOException failure = null;
            try (InputStream ignored = process.getInputStream(); OutputStream ignoredToo = process.getOutputStream()) {
                // Closed by try-with-resources.
            } catch (IOException error) {
                failure = error;
            }
            process.destroy();
            try {
                if (!process.waitFor(1, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                IOException interrupted = new IOException("Interrupted while stopping local command", error);
                if (failure != null) interrupted.addSuppressed(failure);
                failure = interrupted;
            }
            if (failure != null) throw failure;
        }
    }
}
