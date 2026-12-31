package pro.deta.orion.transport.client;

import java.io.Closeable;
import java.io.InputStream;
import java.io.OutputStream;

/** A duplex stream owned by the caller. Closing it releases the underlying connection or command. */
public interface TransportConnection extends Closeable {
    InputStream input();

    OutputStream output();
}
