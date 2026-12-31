package pro.deta.orion.transport.client;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;

/** One authenticated SSH session that runs shell command lines one at a time. */
public interface SshSession extends AutoCloseable {
    /**
     * Runs a shell command line, copying {@code in} to it and its output to {@code out} and {@code err}.
     *
     * @return the command's exit status
     */
    int execute(String command, InputStream in, OutputStream out, OutputStream err, Duration timeout)
            throws TransportException;

    /** Closes the session; a command still running fails. */
    @Override
    void close();
}
