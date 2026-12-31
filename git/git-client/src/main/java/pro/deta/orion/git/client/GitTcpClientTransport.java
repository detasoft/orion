package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.v2.pkt.GitPktLine;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.TcpTransport;
import pro.deta.orion.transport.client.TransportException;
import pro.deta.orion.transport.client.TransportOptions;
import pro.deta.orion.transport.client.Transports;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Blocking transport for the native {@code git://} protocol.
 */
final class GitTcpClientTransport implements GitClientTransport {
    private static final int DEFAULT_PORT = 9418;

    private final Credentials credentials;

    GitTcpClientTransport(Credentials credentials) {
        this.credentials = Objects.requireNonNull(credentials, "credentials");
    }

    @Override
    public GitClientTransportSession open(
            GitClientService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(options, "options");
        Remote remote = validate(remoteUri);
        GitPktLine.Data request = serviceRequest(service, remote);
        if (request.length() > GitPktLine.MAX_PKT_LINE_LENGTH) {
            throw unsupported("Git daemon request exceeds pkt-line limit");
        }
        Socket socket;
        try {
            TcpTransport tcp = (TcpTransport) Transports.open(
                    URI.create("tcp://" + remote.host() + ":" + remote.port()),
                    credentials, new TransportOptions(options.connectTimeout(), options.connectTimeout()));
            socket = tcp.connect(options.readTimeout());
        } catch (TransportException failure) {
            throw new GitClientTransportException(GitCommandClientTransport.kind(failure.kind()), failure.retryable(),
                    "Failed to open native Git TCP session", failure);
        } catch (IllegalArgumentException invalid) {
            throw unsupported(invalid.getMessage());
        }
        try {
            GitClientTransportSession session = GitTimedTransportSession.wrap(new SocketSession(socket), options);
            request.writeTo(session.output());
            session.output().flush();
            return session;
        } catch (IOException error) {
            try {
                socket.close();
            } catch (IOException closing) {
                error.addSuppressed(closing);
            }
            if (error instanceof GitClientTransportException git) throw git;
            throw new GitClientTransportException(GitClientFailure.Kind.TRANSPORT_UNAVAILABLE, true,
                    "Failed to open native Git TCP session", error);
        }
    }

    private static Remote validate(URI remoteUri)
            throws GitClientTransportException {
        Objects.requireNonNull(remoteUri, "remoteUri");
        if (GitTransportScheme.from(remoteUri) != GitTransportScheme.GIT) {
            throw unsupported("Native Git TCP transport requires a git URI");
        }
        if (remoteUri.getHost() == null || remoteUri.getHost().isBlank()) {
            throw unsupported("Native Git TCP URI requires a host");
        }
        if (remoteUri.getRawUserInfo() != null
                || remoteUri.getRawQuery() != null
                || remoteUri.getRawFragment() != null) {
            throw unsupported("Native Git TCP URI contains unsupported components");
        }
        String path = remoteUri.getPath();
        if (path == null || !path.startsWith("/") || path.indexOf('\0') >= 0) {
            throw unsupported("Native Git TCP URI requires a valid absolute repository path");
        }
        int port = remoteUri.getPort() < 0 ? DEFAULT_PORT : remoteUri.getPort();
        return new Remote(remoteUri.getHost(), port, path);
    }

    private static GitClientTransportException unsupported(String message) {
        return new GitClientTransportException(
                GitClientFailure.Kind.PROTOCOL_UNSUPPORTED,
                false,
                message);
    }

    private static GitPktLine.Data serviceRequest(GitClientService service, Remote remote) {
        String payload = service.command()
                + " " + remote.path()
                + "\0host=" + remote.host()
                + ":" + remote.port()
                + "\0";
        return new GitPktLine.Data(payload.getBytes(StandardCharsets.UTF_8));
    }

    private record Remote(String host, int port, String path) {
    }

    private static final class SocketSession implements GitClientTransportSession {
        private final Socket socket;
        private final BufferedByteInputV2 input;
        private final OutputStreamBufferedByteOutput output;

        private SocketSession(Socket socket) throws IOException {
            this.socket = socket;
            input = new BufferedByteInputV2(socket.getInputStream());
            output = new OutputStreamBufferedByteOutput(socket.getOutputStream());
        }

        @Override
        public BufferedByteInputV2 input() {
            return input;
        }

        @Override
        public BufferedByteOutput output() {
            return output;
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
