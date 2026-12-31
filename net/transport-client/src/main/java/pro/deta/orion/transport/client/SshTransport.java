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
import org.apache.sshd.client.auth.password.UserAuthPasswordFactory;
import org.apache.sshd.client.auth.pubkey.UserAuthPublicKeyFactory;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.common.config.keys.KeyUtils;
import java.security.PublicKey;
import java.time.Duration;
import java.util.EnumSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Runs commands over SSH. Each command gets its own client and session, trusting only the credentials' known host
 * keys; closing the command closes all three.
 */
public final class SshTransport implements CommandTransport {
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("orion-ssh-lifetime").factory());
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
    public TransportConnection exec(List<String> argv) throws TransportException {
        String command = command(argv);
        SshClient client = newClient(null);
        ClientSession session = null;
        try {
            session = authenticate(client);
            ClientChannel channel = session.createExecChannel(command);
            channel.setErr(OutputStream.nullOutputStream());
            OpenFuture open = channel.open();
            if (!open.await(options.connectTimeout())) {
                open.cancel();
                throw new TransportException(TransportException.Kind.TIMEOUT, "SSH command did not start in time", null);
            }
            open.verify();
            return new Command(client, session, channel);
        } catch (IOException | RuntimeException failure) {
            closeQuietly(session, failure);
            client.stop();
            throw unavailable(failure, "Cannot start SSH command");
        }
    }

    /**
     * Opens one authenticated session for several commands. A non-null {@code expectedHostKey} must also match the
     * server key; with no known hosts it is the only key trusted. The session and any connection still in progress
     * are closed when {@code lifetime} elapses.
     */
    public SshSession connect(PublicKey expectedHostKey, Duration lifetime) throws TransportException {
        Objects.requireNonNull(lifetime, "lifetime");
        SshClient client = newClient(expectedHostKey);
        AtomicBoolean expired = new AtomicBoolean();
        ScheduledFuture<?> watchdog = WATCHDOG.schedule(() -> {
            expired.set(true);
            client.close(true);
        }, lifetime.toNanos(), TimeUnit.NANOSECONDS);
        try {
            return new Session(client, authenticate(client), watchdog, expired);
        } catch (IOException | RuntimeException failure) {
            watchdog.cancel(false);
            client.stop();
            if (expired.get()) {
                throw new TransportException(TransportException.Kind.TIMEOUT, "SSH session lifetime elapsed", failure);
            }
            throw unavailable(failure, "Cannot open SSH session");
        }
    }

    private SshClient newClient(PublicKey expectedHostKey) {
        SshClient client = SshClient.setUpDefaultClient();
        // Only the supplied credentials may authenticate: no ~/.ssh/config, default keys or agent of the process user.
        client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
        client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        client.setPasswordIdentityProvider(PasswordIdentityProvider.EMPTY_PASSWORDS_PROVIDER);
        client.setUserAuthFactories(credentials.usesPassword()
                ? List.of(UserAuthPasswordFactory.INSTANCE) : List.of(UserAuthPublicKeyFactory.INSTANCE));
        client.setServerKeyVerifier(new SshConnector.HostKeys((session, address, key) -> trusted.isEmpty()
                ? expectedHostKey != null && KeyUtils.compareKeys(expectedHostKey, key)
                : trusted.contains(openSshKey(key))
                        && (expectedHostKey == null || KeyUtils.compareKeys(expectedHostKey, key))));
        client.start();
        return client;
    }

    private ClientSession authenticate(SshClient client) throws IOException {
        try {
            return SshConnector.open(client, user, host, port, credentials::configure,
                    options.connectTimeout(), options.authenticationTimeout());
        } catch (SshConnector.Failure failure) {
            throw translate(failure);
        }
    }

    private static TransportException unavailable(Throwable failure, String message) {
        return failure instanceof TransportException known ? known
                : new TransportException(TransportException.Kind.UNAVAILABLE, message, failure);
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

    public static String openSshKey(PublicKey key) {
        return PublicKeyEntry.toString(key);
    }

    public static String fingerprint(PublicKey key) {
        return KeyUtils.getFingerPrint(key);
    }

    private static String canonical(String key) {
        String[] parts = Objects.requireNonNull(key, "known host key").strip().split("\\s+");
        return parts.length < 2 ? key.strip() : parts[0] + " " + parts[1];
    }

    private static final class Session implements SshSession {
        private final SshClient client;
        private final ClientSession session;
        private final ScheduledFuture<?> watchdog;
        private final AtomicBoolean expired;

        private Session(SshClient client, ClientSession session, ScheduledFuture<?> watchdog, AtomicBoolean expired) {
            this.client = client;
            this.session = session;
            this.watchdog = watchdog;
            this.expired = expired;
        }

        private static long remainingMillis(long deadline) {
            return Math.ceilDiv(deadline - System.nanoTime(), 1_000_000L);
        }

        @Override
        public synchronized int execute(String command, InputStream in, OutputStream out, OutputStream err,
                                        Duration timeout) throws TransportException {
            if (command == null || command.isBlank() || command.indexOf('\0') >= 0) {
                throw new IllegalArgumentException("Remote command is invalid");
            }
            long deadline = System.nanoTime() + timeout.toNanos();
            try (ClientChannel channel = session.createExecChannel(command)) {
                channel.setIn(in);
                channel.setOut(out);
                channel.setErr(err);
                OpenFuture open = channel.open();
                long remaining = remainingMillis(deadline);
                if (remaining <= 0 || !open.await(remaining)) {
                    open.cancel();
                    channel.close(true);
                    throw new TransportException(TransportException.Kind.TIMEOUT, "SSH channel open timed out", null);
                }
                open.verify();
                remaining = remainingMillis(deadline);
                if (remaining <= 0 || channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), remaining)
                        .contains(ClientChannelEvent.TIMEOUT)) {
                    channel.close(true);
                    throw new TransportException(TransportException.Kind.TIMEOUT, "Remote SSH command timed out", null);
                }
                if (expired.get()) {
                    throw new TransportException(TransportException.Kind.TIMEOUT, "SSH session lifetime elapsed", null);
                }
                Integer exitStatus = channel.getExitStatus();
                if (exitStatus == null) {
                    throw new TransportException(TransportException.Kind.UNAVAILABLE,
                            "Remote SSH command returned no exit status", null);
                }
                return exitStatus;
            } catch (TransportException failure) {
                throw failure;
            } catch (IOException | RuntimeException failure) {
                throw new TransportException(expired.get() ? TransportException.Kind.TIMEOUT
                        : TransportException.Kind.UNAVAILABLE, "Remote SSH command failed", failure);
            }
        }

        @Override
        public void close() {
            watchdog.cancel(false);
            try (client; session) {
                // Closed in reverse order: session, then client.
            } catch (IOException ignored) {
                // Closing is best effort; the client is stopped regardless.
            }
        }
    }

    private static final class Command implements TransportConnection {
        private final SshClient client;
        private final ClientSession session;
        private final ClientChannel channel;

        private Command(SshClient client, ClientSession session, ClientChannel channel) {
            this.client = client;
            this.session = session;
            this.channel = channel;
        }

        @Override
        public OutputStream output() { return channel.getInvertedIn(); }

        @Override
        public InputStream input() { return channel.getInvertedOut(); }

        @Override
        public void close() throws IOException {
            try (client; session; channel) {
                // Closed in reverse order: channel, session, client.
            }
        }
    }
}
