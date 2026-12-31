package pro.deta.orion.transport.client;

import java.util.List;

/** Runs a command with separate arguments; the transport quotes them when a remote shell needs it. */
public interface CommandTransport {
    /** The caller owns the connection to stdout and stdin. Standard error is discarded. */
    TransportConnection exec(List<String> argv) throws TransportException;
}
