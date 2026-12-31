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

/** Runs the Git service command against the repository named by the URI through a command transport. */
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
        try {
            CommandTransport transport = (CommandTransport) Transports.open(remoteUri, credentials,
                    new TransportOptions(options.connectTimeout(), options.connectTimeout()));
            return GitTimedTransportSession.wrap(
                    new CommandSession(transport.exec(List.of(service.command(), repository))), options);
        } catch (TransportException failure) {
            throw new GitClientTransportException(kind(failure.kind()), failure.retryable(),
                    "Failed to open Git transport", failure);
        }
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

    private static String repository(URI remoteUri) throws GitClientTransportException {
        Objects.requireNonNull(remoteUri, "remoteUri");
        try {
            if (GitTransportScheme.from(remoteUri) != GitTransportScheme.FILE
                    || remoteUri.getRawAuthority() != null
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
