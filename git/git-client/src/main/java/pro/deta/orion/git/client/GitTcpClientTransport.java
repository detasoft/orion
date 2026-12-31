package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import pro.deta.orion.git.parser.v2.pkt.GitPktLine;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.TcpTransport;
import pro.deta.orion.transport.client.TransportConnection;
import pro.deta.orion.transport.client.TransportException;
import pro.deta.orion.transport.client.Transports;

import java.io.IOException;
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
            InitialRequestService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(options, "options");
        Remote remote = validate(remoteUri);
        GitPktLine.Data request = serviceRequest(service, remote);
        if (request.length() > GitPktLine.MAX_PKT_LINE_LENGTH) {
            throw unsupported("Git daemon request exceeds pkt-line limit");
        }
        TransportConnection connection;
        try {
            TcpTransport tcp = (TcpTransport) Transports.open(
                    URI.create("tcp://" + remote.host() + ":" + remote.port()),
                    credentials, options.connectTimeout());
            connection = tcp.connect(options.readTimeout());
        } catch (TransportException failure) {
            throw new GitClientTransportException(GitCommandClientTransport.kind(failure.kind()), failure.retryable(),
                    "Failed to open native Git TCP session", failure);
        } catch (IllegalArgumentException invalid) {
            throw unsupported(invalid.getMessage());
        }
        try {
            GitClientTransportSession session =
                    GitTimedTransportSession.wrap(new GitStreamSession(connection), options);
            request.writeTo(session.output());
            session.output().flush();
            return session;
        } catch (IOException error) {
            try {
                connection.close();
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

    private static GitPktLine.Data serviceRequest(InitialRequestService service, Remote remote) {
        String payload = service.wireName()
                + " " + remote.path()
                + "\0host=" + remote.host()
                + ":" + remote.port()
                + "\0";
        return new GitPktLine.Data(payload.getBytes(StandardCharsets.UTF_8));
    }

    private record Remote(String host, int port, String path) {
    }
}
