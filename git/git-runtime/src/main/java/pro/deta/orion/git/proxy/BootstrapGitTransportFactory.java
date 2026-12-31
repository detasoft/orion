package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.parser.v2.GitRepository;
import java.util.IdentityHashMap;
import java.util.Collections;
import pro.deta.orion.decision.Decisionable;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.git.client.HostKeyRejectedException;
import java.util.function.BiFunction;

import java.util.Set;
import java.util.Objects;

final class BootstrapGitTransportFactory {
    private final GitRepository peer;
    private final Credentials credentials;
    private final ProxySshConnection ssh;
    private final ConnectionFailureHandler connectionFailures;
    private final BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions;

    BootstrapGitTransportFactory(GitUrl location, Credentials credentials) {
        this(location, credentials, null, null, null);
    }

    GitRepository peer() {
        return peer;
    }

    Credentials credentials() {
        return credentials;
    }

    BootstrapGitTransportFactory(GitUrl location, Credentials credentials, ProxySshConnection ssh,
            ConnectionFailureHandler connectionFailures,
            BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions) {
        this.credentials = Objects.requireNonNull(credentials);
        this.peer = GitClientRepository.open(location.remoteUri(), credentials);
        this.ssh = ssh;
        this.connectionFailures = connectionFailures;
        this.hostKeyDecisions = hostKeyDecisions;
    }

    <T> T withPeer(PeerOperation<T> operation) throws Exception {
        try {
            return operation.run(peer());
        } catch (Exception failure) {
            if (connectionFailures == null) throw failure;
            Exception prepared = failure;
            if (ssh != null && hostKeyDecisions != null) {
                Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
                for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
                    if (cause instanceof Decisionable) break;
                    if (cause instanceof HostKeyRejectedException rejected) {
                        prepared = new DecisionRequiredException(
                                hostKeyDecisions.apply(ssh, rejected), failure);
                        break;
                    }
                }
            }
            throw connectionFailures.handle(prepared);
        }
    }

    @FunctionalInterface
    interface PeerOperation<T> {
        T run(GitRepository peer) throws Exception;
    }
}
