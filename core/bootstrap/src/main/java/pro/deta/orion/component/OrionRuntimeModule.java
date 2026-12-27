package pro.deta.orion.component;

import pro.deta.orion.internal.ChangeMetadata;
import dagger.Module;
import pro.deta.orion.config.OrionConfigurationEditor;
import dagger.Provides;
import jakarta.inject.Named;
import jakarta.inject.Singleton;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.slf4j.LoggerFactory;
import pro.deta.orion.command.audit.CommandAuditRecord;
import pro.deta.orion.command.audit.CommandAuditSink;
import pro.deta.orion.git.client.GitSshClientTransport.HostKeyRejectedException;
import pro.deta.orion.ssh.SshHostKeyDecision;
import pro.deta.orion.OrionAccessControlService;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.decision.DecisionRegistry;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.decision.DecisionAction;
import pro.deta.orion.config.OrionConfigurationConcurrentUpdateException;
import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.PrincipalAddress;
import pro.deta.orion.util.Result;
import pro.deta.orion.internal.OrionExecutor;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.proxy.GitProxyConfiguration;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.proxy.ProxySshConnection;
import pro.deta.orion.schema.orion.v2.Connection;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.util.Subscription;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.decision.ConnectionFailureHandler;
import java.util.function.BiFunction;
import pro.deta.orion.acl.OrionAccessControlServiceImpl;
import pro.deta.orion.agent.server.AgentSessionServer;
import pro.deta.orion.agent.server.connection.AgentControlHandler;
import pro.deta.orion.lifecycle.state.AggregateStateMachine;
import pro.deta.orion.util.ConfigurationContext;
import java.util.ArrayList;
import java.util.Set;
import java.util.UUID;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * Provides runtime services. Decision access is evaluated against current scoped administration rights.
 */
@Module
public class OrionRuntimeModule {
    private static final int MAX_PENDING_DECISIONS = 1024;

    @Provides
    @Singleton
    static DecisionRegistry decisionRegistry(OrionExecutor executor, OrionAccessControlServiceImpl acl) {
        return new DecisionRegistry(MAX_PENDING_DECISIONS, executor, acl::canAdminister);
    }

    @Provides
    @Singleton
    static GitProxyConfiguration gitProxies(GitRepositoryFactory factory, GitRepositories repositories) {
        return new GitProxyConfiguration(factory, repositories);
    }

    @Provides
    static GitConfiguration gitConfiguration(
            GitStorage storage, S3Transport transport, OrionEventManager events, GitRepositories repositories,
            GitRepositoryFactory factory, GitProxyConfiguration router,
            ConfigurationSecrets secrets, OrionConfigurationEditor editor, OrionExecutor executor,
            ConnectionFailureHandler connectionFailures,
            BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions) {
        GitProjectConfiguration projects = new GitProjectConfiguration(storage, transport, events, repositories, secrets);
        Runnable register = () -> {
            synchronized (projects) {
                projects.apply(editor.current().result().valueOrFailure("Cannot read configuration document"),
                        factory::referencesBootstrapRepository);
            }
        };
        return new GitConfiguration(listener -> {
            router.connectionFailures(connectionFailures, hostKeyDecisions);
            Subscription subscription = editor.onRevision(() -> {
                register.run();
                listener.run();
            });
            try {
                register.run();
                return subscription;
            } catch (RuntimeException | Error failure) {
                subscription.close();
                throw failure;
            }
        }, executor, () -> router.activate(editor::current, secrets));
    }

    @Provides
    @Singleton
    public static ConnectionFailureHandler connectionFailures(DecisionRegistry decisions) {
        return new ConnectionFailureHandler(decisions);
    }

    @Provides
    @Singleton
    public static BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> proxyHostKeyDecisions(
            OrionConfigurationEditor editor, CommandAuditSink audit) {
        return (selected, rejected) -> {
            Connection.Ssh connection = selected.connection();
            GitProxyBinding binding = selected.binding();
            if (!connection.host().equalsIgnoreCase(rejected.host()) || connection.port() != rejected.port()) {
                throw new IllegalStateException("Rejected host key belongs to another server", rejected);
            }
            OrionDocumentRevision snapshot = editor.current();
            if (!snapshot.result()
                    .valueOrFailure("Cannot read configuration document")
                    .system().proxies().contains(binding)
                    || !snapshot.result()
                            .valueOrFailure("Cannot read configuration document")
                            .system().connections().contains(connection)) {
                throw new OrionConfigurationConcurrentUpdateException("Connection configuration changed", rejected);
            }
            String key = PublicKeyEntry.toString(rejected.serverKey());
            return SshHostKeyDecision.create(binding.alias(), Optional.empty(),
                    rejected.host(), rejected.port(), rejected.serverKey(),
                    new DecisionAction("Add and trust", true, actor -> trust(editor, audit, snapshot, selected, key, actor)))
                    .valueOrFailure("Could not prepare SSH host key decision");
        };
    }

    private static Result<Void> trust(OrionConfigurationEditor editor, CommandAuditSink audit,
            OrionDocumentRevision snapshot,
            ProxySshConnection selected, String key, PrincipalAddress actor) {
        GitProxyBinding binding = selected.binding();
        Connection.Ssh connection = selected.connection();
        try {
            Set<String> keys = new TreeSet<>(connection.knownHosts());
            keys.add(key);
            Connection.Ssh replacement = new Connection.Ssh(connection.name(), connection.host(), connection.port(),
                    connection.username(), connection.credentialKind(), connection.secret(), keys);
            editor.edit(snapshot,
                    new ChangeMetadata(UserEmail.EMPTY, "Trust SSH host key for " + binding.alias().value()
                    + " approved by " + actor)).update(document -> {
                if (!document.system().proxies().contains(binding)
                        || !document.system().connections().contains(connection)) {
                    throw new OrionConfigurationConcurrentUpdateException("Connection configuration changed", null);
                }
                List<Connection> connections = new ArrayList<>(document.system().connections());
                connections.set(connections.indexOf(connection), replacement);
                OrionDocument.SystemConfiguration system = document.system();
                return new OrionDocument(new OrionDocument.SystemConfiguration(system.accessControl(),
                        system.https(), system.secrets(), system.proxies(), connections,
                        system.oidcProviders(), system.invitations()), document.organizations());
            }).apply();
            recordTrustAudit(audit, binding, actor, "saved");
            return Result.of(null);
        } catch (OrionConfigurationConcurrentUpdateException failure) {
            recordTrustAudit(audit, binding, actor, "configuration-conflict");
            return new Result.Failure<>(Result.FailureCode.GENERAL, "Connection configuration changed", failure);
        } catch (RuntimeException failure) {
            recordTrustAudit(audit, binding, actor, "operation-failed");
            return new Result.Failure<>(Result.FailureCode.GENERAL, "Could not save SSH host key", failure);
        }
    }

    private static void recordTrustAudit(CommandAuditSink audit, GitProxyBinding binding,
            PrincipalAddress actor, String result) {
        try {
            audit.record(new CommandAuditRecord(actor.toString(), UUID.randomUUID().toString(),
                    "", "", binding.publicRepositoryName(), "trust-host-key", Map.of("alias", binding.alias().value()),
                    result.equals("saved") ? "success" : "failed", result, 0, Map.of("scope", "system")));
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(OrionRuntimeModule.class).warn("Could not record SSH trust operation audit");
        }
    }

    @Provides
    @Singleton
    static ConfigurationSecrets configurationSecrets(OrionConfigurationEditor editor,
            OrionKeyMaterial keyMaterial) {
        return new ConfigurationSecrets(() -> editor.current().result()
                .valueOrFailure("Cannot read configuration document"), keyMaterial);
    }

    @Provides
    @Singleton
    @Named("runtime")
    static AggregateStateMachine runtimeStateMachine(OrionRuntimeStateMachine stateMachine) {
        return stateMachine.aggregateStateMachine();
    }

    @Provides
    @Singleton
    static AgentSessionServer agentSessionServer(ConfigurationContext configuration) {
        return new AgentSessionServer(configuration.getBaseDir().resolve("agent-session-server"));
    }

    @Provides
    @Singleton
    static AgentControlHandler agentControlHandler(AgentSessionServer server) {
        return server;
    }

    @Provides
    OrionAccessControlService orionAccessControlService(
            OrionAccessControlServiceImpl orionAccessControlService) {
        return orionAccessControlService;
    }
}
