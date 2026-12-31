package pro.deta.orion.git.client;

import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.transport.client.CommandTransport;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.RunningCommand;
import pro.deta.orion.transport.client.TransportException;
import pro.deta.orion.transport.client.TransportOptions;
import pro.deta.orion.transport.client.Transports;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/** Runs the Git service command against a local or SSH repository through the generic command transport. */
final class GitCommandClientTransport implements GitClientTransport {
    private final Credentials credentials;

    GitCommandClientTransport(Credentials credentials) {
        this.credentials = Objects.requireNonNull(credentials, "credentials");
    }

    @Override
    public GitClientTransportSession open(
            GitClientService service,
            URI remoteUri,
            GitClientOptions options) throws GitClientTransportException {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(options, "options");
        String repository = repository(remoteUri);
        GitClientTransport.checkCredentials(remoteUri, credentials);
        CommandTransport transport;
        try {
            transport = (CommandTransport) Transports.open(remoteUri, credentials,
                    new TransportOptions(options.connectTimeout(), options.connectTimeout()));
        } catch (IllegalArgumentException unsupported) {
            throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                    unsupported.getMessage(), unsupported);
        }
        try {
            return GitTimedTransportSession.wrap(
                    new CommandSession(transport.exec(List.of(service.command(), repository))), options);
        } catch (TransportException failure) {
            Throwable cause = failure.rejectedHostKey()
                    .<Throwable>map(key -> new HostKeyRejectedException(remoteUri.getHost(), port(remoteUri), key, failure))
                    .orElse(failure);
            boolean local = GitTransportScheme.from(remoteUri) == GitTransportScheme.FILE;
            throw new GitClientTransportException(kind(failure.kind()), !local && failure.retryable(),
                    failure.getMessage(), cause);
        }
    }

    private static int port(URI uri) {
        return uri.getPort() < 0 ? 22 : uri.getPort();
    }

    private static GitClientFailure.Kind kind(TransportException.Kind kind) {
        return switch (kind) {
            case UNSUPPORTED -> GitClientFailure.Kind.PROTOCOL_UNSUPPORTED;
            case HOST_KEY -> GitClientFailure.Kind.VERIFICATION_FAILED;
            case AUTHENTICATION -> GitClientFailure.Kind.AUTHENTICATION_FAILED;
            case TIMEOUT -> GitClientFailure.Kind.TIMEOUT;
            case UNAVAILABLE -> GitClientFailure.Kind.TRANSPORT_UNAVAILABLE;
        };
    }

    /** Validates the URI for its scheme and returns the repository argument for the Git service command. */
    static String repository(URI remoteUri) throws GitClientTransportException {
        Objects.requireNonNull(remoteUri, "remoteUri");
        return switch (GitTransportScheme.from(remoteUri)) {
            case FILE -> localRepository(remoteUri);
            case SSH -> sshRepository(remoteUri);
            default -> throw unsupported("Git command transport requires a file or ssh URI");
        };
    }

    private static String sshRepository(URI remoteUri) throws GitClientTransportException {
        if (remoteUri.getHost() == null || remoteUri.getHost().isBlank()) {
            throw unsupported("Git SSH URI requires a host");
        }
        String user = remoteUri.getUserInfo();
        if (user == null || user.isBlank() || user.indexOf(':') >= 0) {
            throw unsupported("Git SSH URI requires a username without a password");
        }
        if (remoteUri.getRawQuery() != null || remoteUri.getRawFragment() != null) {
            throw unsupported("Git SSH URI contains unsupported components");
        }
        String path = remoteUri.getPath();
        if (path == null || path.isBlank() || path.indexOf('\0') >= 0
                || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            throw unsupported("Git SSH URI requires a valid repository path");
        }
        return path;
    }

    private static GitClientTransportException unsupported(String message) {
        return new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false, message);
    }

    private static String localRepository(URI remoteUri) throws GitClientTransportException {
        try {
            if (remoteUri.getRawAuthority() != null
                    || remoteUri.getRawQuery() != null
                    || remoteUri.getRawFragment() != null) {
                throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                        "Local Git transport requires a file URI without extra components");
            }
            Path path = Path.of(remoteUri).toAbsolutePath().normalize();
            if (!Files.isDirectory(path)) {
                throw new GitClientTransportException(GitClientFailure.Kind.TRANSPORT_UNAVAILABLE, false,
                        "Local Git repository is unavailable");
            }
            return path.toString();
        } catch (IllegalArgumentException error) {
            throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                    "Local Git transport requires a file URI without extra components");
        }
    }

    private static final class CommandSession implements GitClientTransportSession {
        private final RunningCommand command;
        private final BufferedByteInputV2 input;
        private final OutputStreamBufferedByteOutput output;

        private CommandSession(RunningCommand command) {
            this.command = command;
            input = new BufferedByteInputV2(command.stdout());
            output = new OutputStreamBufferedByteOutput(command.stdin());
        }

        @Override
        public BufferedByteInputV2 input() { return input; }

        @Override
        public BufferedByteOutput output() { return output; }

        @Override
        public void close() throws IOException { command.close(); }
    }
}
