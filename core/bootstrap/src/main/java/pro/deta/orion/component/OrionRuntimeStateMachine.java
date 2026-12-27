package pro.deta.orion.component;

import pro.deta.orion.git.GitConfiguration;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import pro.deta.orion.acl.OrionAccessControlStateMachine;
import pro.deta.orion.config.OrionConfigurationEditorStateMachine;
import pro.deta.orion.decision.DecisionRegistry;
import pro.deta.orion.event.OrionEventManagerStateMachine;
import pro.deta.orion.internal.OrionExecutorStateMachine;
import pro.deta.orion.lifecycle.state.ActionBinding;
import pro.deta.orion.lifecycle.state.ActionId;
import pro.deta.orion.lifecycle.state.AggregateLifecycleStateMachineAdapter;
import pro.deta.orion.lifecycle.state.AggregateStateMachine;
import pro.deta.orion.lifecycle.state.StateMachineDefinition;
import pro.deta.orion.lifecycle.state.StateTransitionResult;
import pro.deta.orion.transport.TransportLifecycleStateMachine;
import pro.deta.orion.acme.AcmeCertificateServiceStateMachine;

import java.util.List;
import java.util.function.Supplier;

import static pro.deta.orion.lifecycle.state.StandardStateDefinition.DISABLED;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.ERR;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.FIN;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.NEW;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;

/**
 * Root lifecycle state machine for the Orion process.
 *
 * <p>@AiRule Keep startup order explicit: executor, event manager, configuration editor, ACL, Git routes,
 * Agent session server, transports, then ACME renewal. The executor is needed for lifecycle work.
 * The event manager must be
 * running before the editor subscribes to storage events. The editor observes configuration before ACL
 * bootstraps its credentials. After ACL loads, apply the current Git configuration before Agent authentication
 * or public transports start. Failure in either phase must stop startup, except for registered connection
 * decisions on persistent proxies: these proxies stay unavailable while management starts to resolve them. Transports are
 * the final externally visible services. ACME starts afterward so HTTP-01 challenges have a ready listener.
 * Shutdown must use the reverse order so ACME stops before transports, and transports close before Agent
 * authentication and durable registries, and the executor stops last. Cancel pending decisions before
 * stopping children so shutdown does not wait for human input and continuations can still use the executor.</p>
 */
@Singleton
public final class OrionRuntimeStateMachine extends AggregateLifecycleStateMachineAdapter {

    @Inject
    public OrionRuntimeStateMachine(
            OrionExecutorStateMachine executor,
            OrionEventManagerStateMachine eventManager,
            OrionConfigurationEditorStateMachine configuration,
            OrionAccessControlStateMachine accessControl,
            AgentSessionServerStateMachine agentSessionServer,
            TransportLifecycleStateMachine transports,
            AcmeCertificateServiceStateMachine acme,
            GitConfiguration git,
            DecisionRegistry decisions) {
        super(rootStateMachine(executor, eventManager, configuration, accessControl, agentSessionServer,
                transports, acme, git, decisions));
    }

    private static AggregateStateMachine rootStateMachine(
            OrionExecutorStateMachine executor,
            OrionEventManagerStateMachine eventManager,
            OrionConfigurationEditorStateMachine configuration,
            OrionAccessControlStateMachine accessControl,
            AgentSessionServerStateMachine agentSessionServer,
            TransportLifecycleStateMachine transports,
            AcmeCertificateServiceStateMachine acme,
            GitConfiguration git,
            DecisionRegistry decisions) {
        List<RuntimeChild> startOrder = List.of(
                child("executor", executor::start, executor::stop, executor::currentState),
                child("event-manager", eventManager::start, eventManager::stop, eventManager::currentState),
                child("configuration", configuration::start, configuration::stop, configuration::currentState),
                child("access-control", accessControl::start, accessControl::stop, accessControl::currentState),
                child("git-configuration", () -> {
                    if (!RUNNING.equals(accessControl.currentState())) {
                        throw new IllegalStateException("ACL must be running before proxy activation");
                    }
                    git.start();
                }, git::close, () -> git.isRunning() ? RUNNING : DISABLED),
                child("agent-session-server", agentSessionServer::start, agentSessionServer::stop,
                        agentSessionServer::currentState),
                child("transports", transports::start, transports::stop, transports::currentState),
                child("acme", acme::start, acme::stop, acme::currentState));
        ActionBinding<pro.deta.orion.lifecycle.state.Void> start =
                ActionId.START.bind(ignored -> startChildren(startOrder));
        ActionBinding<pro.deta.orion.lifecycle.state.Void> stop =
                ActionId.STOP.bind(ignored -> {
                    decisions.close();
                    return stopChildren(startOrder);
                });
        StateMachineDefinition definition = StateMachineDefinition.define()
                .name("orion")
                .childPropagationMode(StateMachineDefinition.ChildPropagationMode.NONE)
                .child("executor", executor.stateMachine())
                .child("event-manager", eventManager.stateMachine())
                .child("configuration", configuration.stateMachine())
                .child("access-control", accessControl.stateMachine())
                .child("agent-session-server", agentSessionServer.stateMachine())
                .child("transports", transports.stateMachine())
                .child("acme", acme.stateMachine())
                .from(NEW, DISABLED).on(start).to(DISABLED, RUNNING, ERR).post(result ->
                        resolveStartState(result, startOrder))
                .from(NEW, DISABLED).on(stop).to(FIN, ERR)
                .from(RUNNING).on(stop).to(FIN, ERR)
                .from(ERR).on(stop).to(FIN, ERR)
                .build();
        return new AggregateStateMachine(definition);
    }

    private static RuntimeChild child(
            String name,
            RuntimeAction start,
            RuntimeAction stop,
            Supplier<StateMachineDefinition.State> state) {
        return new RuntimeChild(name, start, stop, state);
    }

    private static pro.deta.orion.lifecycle.state.Void startChildren(
            List<RuntimeChild> children) throws Exception {
        for (RuntimeChild child : children) {
            child.start().run();
        }
        return pro.deta.orion.lifecycle.state.Void.EMPTY;
    }

    private static pro.deta.orion.lifecycle.state.Void stopChildren(
            List<RuntimeChild> children) throws Exception {
        Exception failure = null;
        for (int i = children.size() - 1; i >= 0; i--) {
            try {
                children.get(i).stop().run();
            } catch (Exception stopFailure) {
                if (failure == null) {
                    failure = stopFailure;
                } else if (failure != stopFailure) {
                    failure.addSuppressed(stopFailure);
                }
            }
        }
        if (failure != null) throw failure;
        return pro.deta.orion.lifecycle.state.Void.EMPTY;
    }

    private static StateMachineDefinition.State resolveStartState(
            StateTransitionResult result,
            List<RuntimeChild> children) {
        if (result.failed()) {
            return result.defaultState();
        }
        for (RuntimeChild child : children) {
            StateMachineDefinition.State state = child.state().get();
            if (ERR.equals(state)) {
                return ERR;
            }
            if (RUNNING.equals(state)) {
                return RUNNING;
            }
        }
        return DISABLED;
    }

    @FunctionalInterface
    private interface RuntimeAction {
        void run() throws Exception;
    }

    private record RuntimeChild(
            String name,
            RuntimeAction start,
            RuntimeAction stop,
            Supplier<StateMachineDefinition.State> state) {
    }
}
