package pro.deta.orion.ssh;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.session.ClientSession;

import java.io.IOException;
import java.time.Duration;

/**
 * Opens one authenticated session on a started client. Host key policy, client ownership and retries stay with
 * the caller; a failure reports the stage it happened in and closes the session it opened.
 */
public final class SshConnector {
    private SshConnector() {}

    public enum Stage { CONNECT, AUTHENTICATE }

    @FunctionalInterface
    public interface Authentication {
        void configure(ClientSession session) throws IOException;
    }

    public static final class Failure extends IOException {
        private final Stage stage;
        private final boolean timedOut;

        private Failure(Stage stage, boolean timedOut, Throwable cause) {
            super("SSH " + stage.name().toLowerCase() + (timedOut ? " timed out" : " failed"), cause);
            this.stage = stage;
            this.timedOut = timedOut;
        }

        public Stage stage() { return stage; }

        public boolean timedOut() { return timedOut; }
    }

    public static ClientSession open(SshClient client, String user, String host, int port,
            Authentication authentication, Duration connectTimeout, Duration authenticationTimeout) throws Failure {
        ClientSession session;
        try {
            ConnectFuture connect = client.connect(user, host, port);
            if (!connect.await(connectTimeout)) {
                connect.cancel();
                throw new Failure(Stage.CONNECT, true, null);
            }
            session = connect.verify().getSession();
        } catch (Failure failure) {
            throw failure;
        } catch (IOException | RuntimeException error) {
            throw new Failure(Stage.CONNECT, false, error);
        }
        try {
            authentication.configure(session);
            AuthFuture auth = session.auth();
            if (!auth.await(authenticationTimeout)) {
                auth.cancel();
                throw new Failure(Stage.AUTHENTICATE, true, null);
            }
            auth.verify();
            return session;
        } catch (IOException | RuntimeException error) {
            Failure failure = error instanceof Failure stated ? stated : new Failure(Stage.AUTHENTICATE, false, error);
            try {
                session.close();
            } catch (IOException | RuntimeException closeError) {
                failure.addSuppressed(closeError);
            }
            throw failure;
        }
    }
}
