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
import java.util.concurrent.atomic.AtomicReference;

/**
 * Opens one authenticated session on a started client. Host key policy, client ownership and retries stay with
 * the caller; a failure closes the session it opened. A client whose verifier is {@link HostKeys} reports a
 * rejected server key as {@link TransportException.Kind#HOST_KEY}.
 */
final class SshConnector {
    private SshConnector() {}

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

    private static TransportException failure(
            SshClient client, boolean authenticating, boolean timedOut, Throwable cause) {
        PublicKey rejected = client.getServerKeyVerifier() instanceof HostKeys keys ? keys.rejected.get() : null;
        if (rejected != null) {
            return new TransportException(TransportException.Kind.HOST_KEY,
                    "SSH server host key was rejected", cause, rejected);
        }
        if (!authenticating) {
            return new TransportException(timedOut ? TransportException.Kind.TIMEOUT
                    : TransportException.Kind.UNAVAILABLE, "Cannot connect to SSH server", cause);
        }
        return timedOut
                ? new TransportException(TransportException.Kind.TIMEOUT, "SSH authentication timed out", cause)
                : new TransportException(TransportException.Kind.AUTHENTICATION, "SSH authentication failed", cause);
    }

    public static ClientSession open(SshClient client, String user, String host, int port,
            Authentication authentication, Duration connectTimeout, Duration authenticationTimeout)
            throws TransportException {
        ClientSession session;
        try {
            ConnectFuture connect = client.connect(user, host, port);
            if (!connect.await(connectTimeout)) {
                connect.cancel();
                throw failure(client, false, true, null);
            }
            session = connect.verify().getSession();
        } catch (TransportException failure) {
            throw failure;
        } catch (IOException | RuntimeException error) {
            throw failure(client, false, false, error);
        }
        try {
            authentication.configure(session);
            AuthFuture auth = session.auth();
            if (!auth.await(authenticationTimeout)) {
                auth.cancel();
                throw failure(client, true, true, null);
            }
            auth.verify();
            return session;
        } catch (IOException | RuntimeException error) {
            TransportException failure = error instanceof TransportException stated ? stated
                    : failure(client, true, false, error);
            try {
                session.close();
            } catch (IOException | RuntimeException closeError) {
                failure.addSuppressed(closeError);
            }
            throw failure;
        }
    }
}
