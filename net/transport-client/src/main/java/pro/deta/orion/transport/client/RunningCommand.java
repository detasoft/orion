package pro.deta.orion.transport.client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/** A started command. Its error output is discarded; {@link #close()} is idempotent and releases the connection. */
public interface RunningCommand extends AutoCloseable {
    OutputStream stdin();

    InputStream stdout();

    @Override
    void close() throws IOException;
}
