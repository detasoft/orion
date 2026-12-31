package pro.deta.orion.transport.client;

import java.util.List;

/** Runs a command with separate arguments; the transport quotes them when a remote shell needs it. */
public interface CommandTransport {
    RunningCommand exec(List<String> argv) throws TransportException;
}
