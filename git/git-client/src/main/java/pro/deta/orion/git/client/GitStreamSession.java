package pro.deta.orion.git.client;

import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.transport.client.TransportConnection;

import java.io.IOException;

record GitStreamSession(BufferedByteInputV2 input, BufferedByteOutput output, TransportConnection connection)
        implements GitClientTransportSession {
    GitStreamSession(TransportConnection connection) {
        this(new BufferedByteInputV2(connection.input()),
                new OutputStreamBufferedByteOutput(connection.output()), connection);
    }

    @Override
    public void close() throws IOException {
        connection.close();
    }
}
