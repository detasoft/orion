package pro.deta.orion.provisioning;

import org.apache.sshd.common.config.keys.PublicKeyEntry;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.decision.DecisionAction;
import pro.deta.orion.decision.DecisionAnswer;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.ssh.SshHostKeyDecision;
import pro.deta.orion.transport.client.SshCredentials;
import pro.deta.orion.transport.client.SshSession;
import pro.deta.orion.transport.client.SshTransport;
import pro.deta.orion.transport.client.TransportException;
import pro.deta.orion.transport.client.TransportOptions;
import pro.deta.orion.transport.client.Transports;
import pro.deta.orion.util.Result;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;

/**
 * Owns one SSH session within the operation deadline. Host-key approval closes the failed session before waiting;
 * confirmation retries connection establishment once with the approved key, without persisting trust.
 * Waiting for a human decision is interruptible and outside the network operation timeout.
 */
public final class MinaSshOperation implements RemoteCommandExecutor, AutoCloseable {
    private static final int OUTPUT_LIMIT = 16 * 1024;

    private final SshSession session;
    private final ProvisioningOptions options;
    private boolean closed;

    private MinaSshOperation(SshSession session, ProvisioningOptions options) {
        this.session = session;
        this.options = options;
    }

    public static MinaSshOperation open(
            ConnectionFailureHandler failures,
            SshEndpoint endpoint,
            SshCredentials credentials,
            ProvisioningOptions options) throws ProvisioningException {
        if (endpoint == null || credentials == null || options == null) {
            throw new IllegalArgumentException("SSH operation arguments must not be null");
        }
        return connect(failures, endpoint, credentials, options, credentials.knownHosts().isEmpty());
    }

    static MinaSshOperation openWithPassword(
            ConnectionFailureHandler failures,
            SshEndpoint endpoint,
            BootstrapPassword password,
            ProvisioningOptions options) throws ProvisioningException {
        if (password == null) {
            throw new IllegalArgumentException("Bootstrap password must not be null");
        }
        try {
            return password.useOnce(value -> {
                char[] characters = value.toCharArray();
                try (SshCredentials credentials = SshCredentials.password(characters, Set.of())) {
                    return connect(failures, endpoint, credentials, options, true);
                } finally {
                    Arrays.fill(characters, '\0');
                }
            });
        } catch (ProvisioningException | RuntimeException error) {
            throw error;
        } catch (Exception error) {
            throw new ProvisioningException(
                    ProvisioningFailure.AUTHENTICATION, "SSH password authentication failed", error);
        }
    }

    private static MinaSshOperation connect(
            ConnectionFailureHandler failures,
            SshEndpoint endpoint,
            SshCredentials credentials,
            ProvisioningOptions options,
            boolean allowDecision) throws ProvisioningException {
        if (failures == null || endpoint == null || options == null) {
            throw new IllegalArgumentException("SSH operation arguments must not be null");
        }
        SshTransport transport = (SshTransport) Transports.open(address(endpoint), credentials,
                new TransportOptions(options.connectTimeout(), options.authenticationTimeout()));
        try {
            return new MinaSshOperation(
                    transport.connect(endpoint.expectedHostKey(), options.operationTimeout()), options);
        } catch (TransportException error) {
            if (error.kind() != TransportException.Kind.HOST_KEY) {
                ProvisioningFailure failure = switch (error.kind()) {
                    case TIMEOUT -> ProvisioningFailure.TIMEOUT;
                    case AUTHENTICATION -> ProvisioningFailure.AUTHENTICATION;
                    default -> ProvisioningFailure.CONNECTION;
                };
                throw new ProvisioningException(failure, message(failure), error);
            }
            ProvisioningException rejected = new ProvisioningException(
                    ProvisioningFailure.HOST_IDENTITY, "SSH server host key was rejected", error);
            if (!allowDecision) throw rejected;
            PublicKey key = error.rejectedHostKey().orElseThrow();
            try {
                Decision prepared = SshHostKeyDecision.create(
                        new HostKeyApproval(endpoint, PublicKeyEntry.toString(key)),
                        Optional.empty(), endpoint.host(), endpoint.port(), key,
                        new DecisionAction("Trust this attempt", false, actor -> Result.of(null)))
                        .valueOrFailure("Could not prepare SSH host key decision");
                DecisionRequiredException registered = (DecisionRequiredException) failures.handle(
                        new DecisionRequiredException(prepared, rejected));
                Result<DecisionAnswer> answer = registered.decision().result().toCompletableFuture().get();
                if (!(answer instanceof Result.Success<DecisionAnswer> accepted)
                        || accepted.value().action() != 0) throw rejected;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ProvisioningException(ProvisioningFailure.HOST_IDENTITY,
                        "SSH host key confirmation was interrupted", interrupted);
            } catch (ExecutionException | RuntimeException confirmationFailure) {
                throw new ProvisioningException(ProvisioningFailure.HOST_IDENTITY,
                        "SSH host key confirmation failed", confirmationFailure);
            }
            SshEndpoint approved = new SshEndpoint(endpoint.host(), endpoint.port(), endpoint.username(), key);
            return connect(failures, approved, credentials, options, false);
        }
    }

    private static URI address(SshEndpoint endpoint) {
        try {
            return new URI("ssh", endpoint.username(), endpoint.host(), endpoint.port(), null, null, null);
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("SSH endpoint is invalid", invalid);
        }
    }

    public synchronized RemoteCommandResult execute(String command, byte[] input) throws ProvisioningException {
        try (OwnedCommandInput suppliedInput = new OwnedCommandInput(input)) {
            return execute(command, suppliedInput.stream());
        }
    }

    @Override
    public synchronized RemoteCommandResult execute(
            String command,
            InputStream input) throws ProvisioningException {
        if (closed) {
            throw new ProvisioningException(
                    ProvisioningFailure.CONNECTION, "SSH provisioning operation is closed");
        }
        if (input == null) {
            throw new IllegalArgumentException("Remote command input must not be null");
        }
        BoundedOutput stdout = new BoundedOutput(OUTPUT_LIMIT);
        BoundedOutput stderr = new BoundedOutput(OUTPUT_LIMIT);
        try {
            int exitStatus = session.execute(command, input, stdout, stderr, options.commandTimeout());
            return new RemoteCommandResult(
                    exitStatus, stdout.bytes(), stderr.bytes(), stdout.truncated(), stderr.truncated());
        } catch (TransportException error) {
            if (error.kind() == TransportException.Kind.TIMEOUT) {
                throw new ProvisioningException(
                        ProvisioningFailure.TIMEOUT, "SSH provisioning operation timed out", error);
            }
            throw new ProvisioningException(
                    ProvisioningFailure.REMOTE_COMMAND, "Remote SSH command failed", error);
        }
    }

    @Override
    public synchronized void close() {
        if (!closed) {
            closed = true;
            session.close();
        }
    }

    private record HostKeyApproval(SshEndpoint endpoint, String key) { }

    private static String message(ProvisioningFailure failure) {
        return switch (failure) {
            case TIMEOUT -> "SSH provisioning operation timed out";
            case AUTHENTICATION -> "SSH public-key authentication failed";
            default -> "SSH connection failed";
        };
    }

    private static final class BoundedOutput extends OutputStream {
        private final int limit;
        private final ByteArrayOutputStream output;
        private boolean truncated;

        private BoundedOutput(int limit) {
            this.limit = limit;
            output = new ByteArrayOutputStream(limit);
        }

        @Override
        public synchronized void write(int value) {
            if (output.size() < limit) {
                output.write(value);
            } else {
                truncated = true;
            }
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            int accepted = Math.min(length, limit - output.size());
            if (accepted > 0) {
                output.write(bytes, offset, accepted);
            }
            if (accepted < length) {
                truncated = true;
            }
        }

        private synchronized byte[] bytes() {
            return output.toByteArray();
        }

        private synchronized boolean truncated() {
            return truncated;
        }
    }
}
