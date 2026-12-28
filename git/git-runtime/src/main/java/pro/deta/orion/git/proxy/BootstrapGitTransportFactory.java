package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.parser.v2.GitRepository;
import java.util.IdentityHashMap;
import java.util.Collections;
import pro.deta.orion.decision.Decisionable;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.git.client.GitSshClientTransport.HostKeyRejectedException;
import java.util.function.BiFunction;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.git.client.GitRemoteClientTransport;
import pro.deta.orion.git.client.GitTransportScheme;

import java.net.http.HttpClient;
import java.util.Set;
import java.util.Objects;

final class BootstrapGitTransportFactory {
    private static final GitClientOptions OPTIONS = GitClientOptions.defaults();

    private final GitAuthorizer authorizer;
    private final ProxySshConnection ssh;
    private final ConnectionFailureHandler connectionFailures;
    private final BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions;

    BootstrapGitTransportFactory(GitAuthorizer authorizer) {
        this(authorizer, null, null, null);
    }

    GitRepository peer(GitUrl location, GitClientTransport transport) {
        return new GitClientRepository(location.remoteUri(), transport, OPTIONS);
    }

    GitAuthorizer authorizer() {
        return authorizer;
    }

    BootstrapGitTransportFactory(GitAuthorizer authorizer, ProxySshConnection ssh,
            ConnectionFailureHandler connectionFailures,
            BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions) {
        this.authorizer = Objects.requireNonNull(authorizer);
        this.ssh = ssh;
        this.connectionFailures = connectionFailures;
        this.hostKeyDecisions = hostKeyDecisions;
    }

    <T> T withTransport(
            GitUrl location,
            TransportOperation<T> operation) throws Exception {
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(operation, "operation");
        GitTransportScheme scheme = GitTransportScheme.from(location.remoteUri());
        boolean http = scheme == GitTransportScheme.HTTP || scheme == GitTransportScheme.HTTPS;
        GitCredentials credentials = authorizer.authorize();
        try (credentials;
             HttpClient client = http ? HttpClient.newBuilder()
                     .connectTimeout(OPTIONS.connectTimeout())
                     .followRedirects(HttpClient.Redirect.NEVER).build() : null) {
            return operation.run(location, new GitRemoteClientTransport(
                    client, credentials, authorizer.knownHosts(), scheme == GitTransportScheme.HTTP));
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
    interface TransportOperation<T> {
        T run(GitUrl location, GitClientTransport transport) throws Exception;
    }
}
