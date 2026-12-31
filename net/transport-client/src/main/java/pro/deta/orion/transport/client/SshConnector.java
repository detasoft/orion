package pro.deta.orion.transport.client;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;

import java.io.IOException;
import java.net.SocketAddress;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opens one authenticated session on a started client. Host key policy, client ownership and retries stay with
 * the caller; a failure reports the stage it happened in and closes the session it opened. A client whose verifier
 * is {@link HostKeys} reports a rejected server key as {@link Stage#HOST_KEY}.
 */
public final class SshConnector {
    private SshConnector() {}

    public enum Stage { CONNECT, HOST_KEY, AUTHENTICATE }

    @FunctionalInterface
    public interface Authentication {
        void configure(ClientSession session) throws IOException;
    }

    /** Delegates the trust decision and remembers the first key it rejected. */
    public static final class HostKeys implements ServerKeyVerifier {
        private final ServerKeyVerifier delegate;
        private final AtomicReference<PublicKey> rejected = new AtomicReference<>();

        public HostKeys(ServerKeyVerifier delegate) { this.delegate = delegate; }

        @Override
        public boolean verifyServerKey(ClientSession session, SocketAddress address, PublicKey key) {
            boolean accepted = delegate.verifyServerKey(session, address, key);
            if (!accepted) rejected.compareAndSet(null, key);
            return accepted;
        }
    }

    public static final class Failure extends IOException {
        private final Stage stage;
        private final boolean timedOut;
        private final PublicKey rejectedKey;

        private Failure(Stage stage, boolean timedOut, PublicKey rejectedKey, Throwable cause) {
            super("SSH " + stage.name().toLowerCase().replace('_', ' ') + (timedOut ? " timed out" : " failed"), cause);
            this.stage = stage;
            this.timedOut = timedOut;
            this.rejectedKey = rejectedKey;
        }

        public Stage stage() { return stage; }

        public boolean timedOut() { return timedOut; }

        public Optional<PublicKey> rejectedKey() { return Optional.ofNullable(rejectedKey); }
    }

    private static Failure failure(SshClient client, Stage stage, boolean timedOut, Throwable cause) {
        PublicKey rejected = client.getServerKeyVerifier() instanceof HostKeys keys ? keys.rejected.get() : null;
        return rejected == null ? new Failure(stage, timedOut, null, cause)
                : new Failure(Stage.HOST_KEY, false, rejected, cause);
    }

    public static ClientSession open(SshClient client, String user, String host, int port,
            Authentication authentication, Duration connectTimeout, Duration authenticationTimeout) throws Failure {
        ClientSession session;
        try {
            ConnectFuture connect = client.connect(user, host, port);
            if (!connect.await(connectTimeout)) {
                connect.cancel();
                throw failure(client, Stage.CONNECT, true, null);
            }
            session = connect.verify().getSession();
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException error) {
            throw failure(client, Stage.CONNECT, false, error);
        }
        try {
            authentication.configure(session);
            AuthFuture auth = session.auth();
            if (!auth.await(authenticationTimeout)) {
                auth.cancel();
                throw failure(client, Stage.AUTHENTICATE, true, null);
            }
            auth.verify();
            return session;
        } catch (IOException | RuntimeException error) {
            Failure failure = error instanceof Failure stated ? stated : failure(client, Stage.AUTHENTICATE, false, error);
            try {
                session.close();
            } catch (IOException | RuntimeException closeError) {
                failure.addSuppressed(closeError);
            }
            throw failure;
        }
    }
}
