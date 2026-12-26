package pro.deta.orion.git.parser.v2.storage.shared;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * One mutable pack's random-access bytes. Finish writing and flush before publishing its index.
 * Closing releases this handle; the creating storage access decides whether its bytes are retained
 * or deleted. It publishes neither the index nor refs.
 */
public interface PackHandle extends AutoCloseable {
    default void writeHeader() throws IOException {
        write(0, ByteBuffer.allocate(8).putInt(0x4f52504b).putInt(1).flip());
    }

    int read(long offset, ByteBuffer target) throws IOException;

    void write(long offset, ByteBuffer source) throws IOException;

    long size() throws IOException;

    void truncate(long size) throws IOException;

    void flush() throws IOException;

    boolean isOpen();

    @Override
    void close() throws IOException;

}
