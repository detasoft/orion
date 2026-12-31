package pro.deta.orion.transport.client;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.PasswordIdentityProvider;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Runs commands over SSH. Each command gets its own client and session, trusting only the credentials' known host
 * keys; closing the command closes all three.
 */
public final class SshTransport implements Transport, CommandTransport {
    private static final Pattern EXECUTABLE = Pattern.compile("[A-Za-z0-9_./-]+");

    private final String user;
    private final String host;
    private final int port;
    private final SshCredentials credentials;
    private final TransportOptions options;
    private final Set<String> trusted;

    SshTransport(URI uri, SshCredentials credentials, TransportOptions options) {
        String userInfo = uri.getUserInfo();
        if (userInfo == null || userInfo.isBlank() || userInfo.indexOf(':') >= 0) {
            throw new IllegalArgumentException("SSH address requires a username without a password");
        }
        this.user = userInfo;
        this.host = uri.getHost();
        this.port = uri.getPort() < 0 ? 22 : uri.getPort();
        this.credentials = credentials;
        this.options = options;
        this.trusted = credentials.knownHosts().stream().map(SshTransport::canonical).collect(Collectors.toSet());
    }

    @Override
    public RunningCommand exec(List<String> argv) throws TransportException {
        String command = command(argv);
        SshClient client = SshClient.setUpDefaultClient();
        // Only the supplied credentials may authenticate: no ~/.ssh/config, default keys or agent of the process user.
        client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.setPasswordIdentityProvider(PasswordIdentityProvider.EMPTY_PASSWORDS_PROVIDER);
        client.setServerKeyVerifier(new SshConnector.HostKeys(
                (session, address, key) -> trusted.contains(PublicKeyEntry.toString(key))));
        client.start();
        ClientSession session = null;
        try {
            session = SshConnector.open(client, user, host, port, credentials::configure,
                    options.connectTimeout(), options.authenticationTimeout());
            ClientChannel channel = session.createExecChannel(command);
            channel.setErr(OutputStream.nullOutputStream());
            OpenFuture open = channel.open();
            if (!open.await(options.connectTimeout())) {
                open.cancel();
                throw new TransportException(TransportException.Kind.TIMEOUT, "SSH command did not start in time", null);
            }
            open.verify();
            return new Command(client, session, channel);
        } catch (SshConnector.Failure failure) {
            client.stop();
            throw translate(failure);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(session, failure);
            client.stop();
            if (failure instanceof TransportException known) throw known;
            throw new TransportException(TransportException.Kind.UNAVAILABLE, "Cannot start SSH command", failure);
        }
    }

    private static TransportException translate(SshConnector.Failure failure) {
        return switch (failure.stage()) {
            case HOST_KEY -> new TransportException(TransportException.Kind.HOST_KEY,
                    "SSH server host key was rejected", failure, failure.rejectedKey().orElseThrow());
            case AUTHENTICATE -> failure.timedOut()
                    ? new TransportException(TransportException.Kind.TIMEOUT, "SSH authentication timed out", failure)
                    : new TransportException(TransportException.Kind.AUTHENTICATION, "SSH authentication failed", failure);
            case CONNECT -> new TransportException(failure.timedOut()
                    ? TransportException.Kind.TIMEOUT : TransportException.Kind.UNAVAILABLE,
                    "Cannot connect to SSH server", failure);
        };
    }

    private static void closeQuietly(ClientSession session, Throwable failure) {
        if (session == null) return;
        try {
            session.close();
        } catch (IOException | RuntimeException closeError) {
            failure.addSuppressed(closeError);
        }
    }

    /**
     * Leaves the executable name unquoted, because servers such as Orion's Git endpoint match it literally, and
     * quotes every argument for the remote shell.
     */
    static String command(List<String> argv) {
        if (argv.isEmpty()) {
            throw new IllegalArgumentException("Command must not be empty");
        }
        if (!EXECUTABLE.matcher(argv.getFirst()).matches()) {
            throw new IllegalArgumentException("Executable name must match " + EXECUTABLE.pattern());
        }
        StringBuilder command = new StringBuilder(argv.getFirst());
        argv.stream().skip(1).forEach(argument -> command.append(' ').append(quote(argument)));
        return command.toString();
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String canonical(String key) {
        String[] parts = Objects.requireNonNull(key, "known host key").strip().split("\\s+");
        return parts.length < 2 ? key.strip() : parts[0] + " " + parts[1];
    }

    private static final class Command implements RunningCommand {
        private final SshClient client;
        private final ClientSession session;
        private final ClientChannel channel;

        private Command(SshClient client, ClientSession session, ClientChannel channel) {
            this.client = client;
            this.session = session;
            this.channel = channel;
        }

        @Override
        public OutputStream stdin() { return channel.getInvertedIn(); }

        @Override
        public InputStream stdout() { return channel.getInvertedOut(); }

        @Override
        public void close() throws IOException {
            try (client; session; channel) {
                // Closed in reverse order: channel, session, client.
            }
        }
    }
}
