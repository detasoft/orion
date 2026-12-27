package pro.deta.orion.transport.git;

import pro.deta.orion.test.integration.git.FileTestSupport;
import pro.deta.orion.git.nativestorage.GitStorage;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.sun.management.UnixOperatingSystemMXBean;
import jakarta.inject.Singleton;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.bootstrap.config.GitTransportConfig;
import pro.deta.orion.lifecycle.state.*;
import pro.deta.orion.lifecycle.state.Void;
import pro.deta.orion.util.Result;

import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static pro.deta.orion.lifecycle.state.StateMachineEventType.AFTER_STATE_ENTERED;
import static pro.deta.orion.lifecycle.state.StateMachineEventType.TRANSITION_FINISHED;
import static pro.deta.orion.lifecycle.state.StateMachineEventType.TRANSITION_FUNCTION_STARTED;
import static pro.deta.orion.lifecycle.state.StateMachineEventType.TRANSITION_FUNCTION_FINISHED;
import static pro.deta.orion.lifecycle.state.StateMachineEventType.TRANSITION_STARTED;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.*;

class GitNativeTransportStateMachineTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void disabledNativeTransportDoesNotBindSocket() {
        GitNativeTransportService service = new GitNativeTransportService(
                config(false),
                new DefaultGitNativeRepositoryService(
                        FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "repo")));

        service.onStart();

        assertFalse(service.isRunning());
        assertEquals(0, service.boundPort());
    }

    @Test
    void enabledNativeTransportBindsLoopbackPortZero() {
        GitNativeTransportService service = new GitNativeTransportService(
                config(true),
                new DefaultGitNativeRepositoryService(
                        FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "repo")));

        try {
            service.onStart();

            assertTrue(service.isRunning());
            assertTrue(service.boundPort() > 0);
        } finally {
            service.onStop();
        }

        assertFalse(service.isRunning());
    }

    @Test
    void occupiedPortFailureCanBeStoppedAndStartedAfterThePortIsReleased() throws Exception {
        GitTransportConfig config = config(true);
        GitNativeTransportService service =
                new GitNativeTransportService(
                        config,
                        new DefaultGitNativeRepositoryService(
                                FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "repo")));

        try {
            try (ServerSocket occupied = new ServerSocket()) {
                occupied.bind(new InetSocketAddress("127.0.0.1", 0));
                config.setPort(occupied.getLocalPort());

                IllegalStateException failure = assertThrows(IllegalStateException.class, service::onStart);
                assertTrue(failure.getCause() instanceof BindException);
                assertFalse(service.isRunning());
                assertEquals(0, service.boundPort());
                service.onStop();
                service.onStop();
            }

            service.onStart();
            assertTrue(service.isRunning());
            assertEquals(config.getPort(), service.boundPort());
        } finally {
            service.onStop();
        }

        assertFalse(service.isRunning());
        assertEquals(0, service.boundPort());
        try (ServerSocket rebound = new ServerSocket()) {
            rebound.bind(new InetSocketAddress("127.0.0.1", config.getPort()));
            assertEquals(config.getPort(), rebound.getLocalPort());
        }
    }

    @Test
    void failedBindsDoNotRetainFileDescriptors() throws Exception {
        OperatingSystemMXBean operatingSystem = ManagementFactory.getOperatingSystemMXBean();
        assumeTrue(operatingSystem instanceof UnixOperatingSystemMXBean,
                "The runtime does not expose the open file descriptor count");
        UnixOperatingSystemMXBean unix = (UnixOperatingSystemMXBean) operatingSystem;
        GitTransportConfig config = config(true);
        GitNativeTransportService service =
                new GitNativeTransportService(
                        config,
                        new DefaultGitNativeRepositoryService(
                                FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "repo")));

        try (ServerSocket occupied = new ServerSocket()) {
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            config.setPort(occupied.getLocalPort());
            assertThrows(IllegalStateException.class, service::onStart);
            service.onStop();
            long before = unix.getOpenFileDescriptorCount();

            for (int attempt = 0; attempt < 32; attempt++) {
                assertThrows(IllegalStateException.class, service::onStart);
                service.onStop();
            }

            long after = unix.getOpenFileDescriptorCount();
            assertTrue(after <= before,
                    () -> "Failed binds retained descriptors: before=" + before + ", after=" + after);
        } finally {
            service.onStop();
        }
    }

    @Test
    void acceptedNativeConnectionRunsOnVirtualThread() throws Exception {
        CountDownLatch handled = new CountDownLatch(1);
        AtomicBoolean virtualThread = new AtomicBoolean();
        RecordingNativeGitRepositoryProvider provider =
                new RecordingNativeGitRepositoryProvider(
                        handled,
                        virtualThread);
        GitNativeTransportService service = new GitNativeTransportService(
                config(true),
                new DefaultGitNativeRepositoryService(provider));

        try {
            service.onStart();
            try (Socket socket = new Socket("127.0.0.1", service.boundPort())) {
                OutputStream output = socket.getOutputStream();
                output.write("002dgit-upload-pack /repo.git\0host=localhost\0"
                        .getBytes(StandardCharsets.US_ASCII));
                output.flush();
                assertTrue(handled.await(5, TimeUnit.SECONDS));
            }
        } finally {
            service.onStop();
        }

        assertTrue(virtualThread.get());
    }

    @Test
    void stopClosesAnAcceptedConnectionBlockedInTheProtocol() throws Exception {
        CountDownLatch handled = new CountDownLatch(1);
        GitNativeTransportService service = new GitNativeTransportService(
                config(true),
                new DefaultGitNativeRepositoryService(
                        new RecordingNativeGitRepositoryProvider(
                                handled,
                                new AtomicBoolean())));

        try (ConnectionFailureLogCapture logs = new ConnectionFailureLogCapture()) {
            service.onStart();
            try (SocketChannel channel = SocketChannel.open(
                    new InetSocketAddress("127.0.0.1", service.boundPort()))) {
                channel.write(ByteBuffer.wrap(
                        "002dgit-upload-pack /repo.git\0host=localhost\0"
                                .getBytes(StandardCharsets.US_ASCII)));
                assertTrue(handled.await(5, TimeUnit.SECONDS));

                service.onStop();
                service.onStop();

                assertTrue(awaitEndOfInput(channel, Duration.ofSeconds(2)));
                assertFalse(logs.hasConnectionFailure());
            } finally {
                service.onStop();
            }
        }
    }

    @Test
    void genuineClientEofStillWarns() throws Exception {
        GitNativeTransportService service = new GitNativeTransportService(
                config(true),
                new DefaultGitNativeRepositoryService(
                        FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "repo")));

        try (ConnectionFailureLogCapture logs = new ConnectionFailureLogCapture()) {
            service.onStart();
            try (Socket socket = new Socket("127.0.0.1", service.boundPort())) {
                socket.getOutputStream().write("00".getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                socket.shutdownOutput();

                assertTrue(logs.awaitConnectionFailure(Duration.ofSeconds(5)));
            } finally {
                service.onStop();
            }
        }
    }

    @Test
    void nativeGitStateMachineIsDaggerManaged() {
        assertTrue(GitNativeTransportStateMachine.class.isAnnotationPresent(Singleton.class));
    }

    @Test
    void startThenStopReachesFinishedState() {
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        GitNativeTransportStateMachine machine = machine(service);

        assertEquals(NEW, machine.currentState());
        assertTrue(service.isEnabled());
        assertEquals(Set.of(machine.startAction().id(), machine.stopAction().id()), machine.stateMachine().availableActions());

        machine.start();
        assertEquals(RUNNING, machine.currentState());
        assertEquals(1, service.startCalls());
        assertEquals(0, service.stopCalls());

        machine.stop();
        assertEquals(FIN, machine.currentState());
        assertTrue(machine.stateMachine().status().terminal());
        assertTrue(machine.stateMachine().availableActions().isEmpty());
        assertEquals(1, service.stopCalls());
    }

    @Test
    void stopBeforeStartReachesFinishedStateWithoutStartingService() {
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        GitNativeTransportStateMachine machine = machine(service);

        machine.stop();

        assertEquals(FIN, machine.currentState());
        assertEquals(0, service.startCalls());
        assertEquals(0, service.stopCalls());
    }

    @Test
    void startFailureMovesToErrorAndCanStillBeStopped() {
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        RuntimeException failure = new RuntimeException("start failed");
        service.failStartWith(failure);
        GitNativeTransportStateMachine machine = machine(service);

        StateTransitionFailedException exception = assertThrows(StateTransitionFailedException.class, machine::start);
        assertSame(failure, exception.getCause());
        assertEquals(ERR, machine.currentState());

        machine.stop();

        assertEquals(FIN, machine.currentState());
        assertEquals(1, service.startCalls());
        assertEquals(1, service.stopCalls());
    }

    @Test
    void finishedStateRejectsFurtherActions() {
        GitNativeTransportStateMachine machine =
                machine(new RecordingGitNativeTransportService());

        machine.stop();

        assertThrows(InvalidStateTransitionException.class, machine::start);
        assertThrows(InvalidStateTransitionException.class, machine::stop);
    }

    @Test
    void exposedActionBindingCanBeExecutedDirectly() {
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        GitNativeTransportStateMachine machine = machine(service);

        machine.stateMachine().execute(machine.startAction(), Void.EMPTY);

        assertEquals(RUNNING, machine.currentState());
        assertEquals(1, service.startCalls());
    }

    @Test
    void definitionReportsAvailableActionsAndRejectsSecondMachine() {
        GitNativeTransportStateMachine machine =
                machine(new RecordingGitNativeTransportService());

        assertEquals(Set.of(machine.startAction().id(), machine.stopAction().id()), machine.definition().availableActions(NEW));
        assertEquals(
                Set.of(machine.startAction().id(), machine.stopAction().id()),
                machine.definition().availableActions(StandardStateDefinition.DISABLED));
        assertEquals(Set.of(machine.stopAction().id()), machine.definition().availableActions(RUNNING));
        assertEquals(Set.of(machine.stopAction().id()), machine.definition().availableActions(ERR));
        assertTrue(machine.definition().availableActions(FIN).isEmpty());
        assertThrows(IllegalStateException.class, () -> machine.definition().newStateMachine());
    }

    @Test
    void describeIncludesCurrentStateAndNativeTransportDiagram() {
        GitNativeTransportStateMachine machine =
                machine(new RecordingGitNativeTransportService());

        assertTrue(machine.stateMachine().describe().contains("state: NEW"));
        assertTrue(machine.stateMachine().describe().contains("in progress: <none>"));
        assertTrue(machine.stateMachine().describe().contains("NEW --START--> [DISABLED, RUNNING, ERR]"));
        assertTrue(machine.stateMachine().describe().contains("DISABLED --START--> [DISABLED, RUNNING, ERR]"));
        assertTrue(machine.stateMachine().describe().contains("RUNNING --STOP--> FIN (fail -> ERR)"));
    }

    @Test
    void subscriptionCanBeAttachedToWrapper() {
        GitNativeTransportStateMachine machine =
                machine(new RecordingGitNativeTransportService());
        List<StateMachineEvent> events = new ArrayList<>();

        machine.stateMachine().subscribe(events::add);
        machine.start();

        assertEquals(
                List.of(
                        TRANSITION_STARTED,
                        TRANSITION_FUNCTION_STARTED,
                        TRANSITION_FUNCTION_FINISHED,
                        AFTER_STATE_ENTERED,
                        TRANSITION_FINISHED),
                events.stream().map(StateMachineEvent::type).toList());
        assertEquals(RUNNING, events.get(3).currentState());
    }

    @Test
    void disabledMachineMovesToDisabledAfterServiceReportsDisabled() {
        AtomicBoolean serviceResolved = new AtomicBoolean(false);
        GitNativeTransportStateMachine machine = new GitNativeTransportStateMachine(() -> {
            serviceResolved.set(true);
            return new RecordingGitNativeTransportService(false);
        });

        assertEquals(NEW, machine.currentState());

        machine.start();
        assertEquals(DISABLED, machine.currentState());
        machine.stop();

        assertTrue(serviceResolved.get());
        assertEquals(FIN, machine.currentState());
    }

    @Test
    void doubleStopThrowsAfterTerminalState() {
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        GitNativeTransportStateMachine machine = machine(service);

        machine.start();
        machine.stop();

        assertThrows(InvalidStateTransitionException.class, machine::stop);
        assertEquals(FIN, machine.currentState());
        assertEquals(1, service.stopCalls());
    }

    @Test
    void startAfterFailedStartThrowsInvalidStateTransition() {
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        service.failStartWith(new RuntimeException("start failed"));
        GitNativeTransportStateMachine machine = machine(service);

        assertThrows(StateTransitionFailedException.class, machine::start);
        assertEquals(ERR, machine.currentState());
        assertEquals(1, service.startCalls());

        assertThrows(InvalidStateTransitionException.class, machine::start);
        assertEquals(ERR, machine.currentState());
        assertEquals(1, service.startCalls());
    }

    @Test
    void concurrentStartAndStopSerializeTransitions() throws InterruptedException {
        CountDownLatch startEntering = new CountDownLatch(1);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch stopQueued = new CountDownLatch(1);
        RecordingGitNativeTransportService service = new RecordingGitNativeTransportService();
        service.blockStartWith(startEntering, startGate);
        GitNativeTransportStateMachine machine = machine(service);

        AtomicReference<Throwable> startError = new AtomicReference<>();
        AtomicReference<Throwable> stopError = new AtomicReference<>();

        Thread startThread = new Thread(() -> {
            try { machine.start(); } catch (Throwable t) { startError.set(t); }
        });
        Thread stopThread = new Thread(() -> {
            stopQueued.countDown();
            try { machine.stop(); } catch (Throwable t) { stopError.set(t); }
        });

        startThread.start();
        assertTrue(startEntering.await(5, TimeUnit.SECONDS), "start did not enter service within timeout");

        // start holds the state-machine lock inside onStart(); stop will block until start releases it
        stopThread.start();
        assertTrue(stopQueued.await(5, TimeUnit.SECONDS), "stop thread did not queue within timeout");

        startGate.countDown();
        assertTrue(startThread.join(Duration.ofSeconds(5)));
        assertTrue(stopThread.join(Duration.ofSeconds(5)));

        assertNull(startError.get(), "start threw unexpectedly");
        assertNull(stopError.get(), "stop threw unexpectedly");
        assertEquals(FIN, machine.currentState());
        assertEquals(1, service.startCalls());
        assertEquals(1, service.stopCalls());
    }

    private static GitNativeTransportStateMachine machine(RecordingGitNativeTransportService service) {
        return new GitNativeTransportStateMachine(() -> service);
    }

    private static boolean awaitEndOfInput(
            SocketChannel channel,
            Duration timeout) throws Exception {
        channel.configureBlocking(false);
        long deadline = System.nanoTime() + timeout.toNanos();
        ByteBuffer buffer = ByteBuffer.allocate(1024);
        try (Selector selector = Selector.open()) {
            channel.register(selector, SelectionKey.OP_READ);
            while (System.nanoTime() < deadline) {
                int read = channel.read(buffer);
                if (read < 0) {
                    return true;
                }
                if (read > 0) {
                    buffer.clear();
                    continue;
                }
                long remaining = deadline - System.nanoTime();
                selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                selector.selectedKeys().clear();
            }
        }
        return false;
    }

    private static GitTransportConfig config(boolean enabled) {
        GitTransportConfig config = new GitTransportConfig("127.0.0.1", 0);
        config.setEnabled(enabled);
        return config;
    }

    private final class RecordingNativeGitRepositoryProvider
            extends GitRepositories {
        @Override
        public void close() {
            delegate.close();
        }

        private final GitRepositories delegate =
                FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "repo");
        private final CountDownLatch handled;
        private final AtomicBoolean virtualThread;

        private RecordingNativeGitRepositoryProvider(
                CountDownLatch handled,
                AtomicBoolean virtualThread) {
            this.handled = handled;
            this.virtualThread = virtualThread;
            delegate.create("repo");
        }

        @Override
        public boolean isPublicRepositoryName(String repositoryName) {
            return delegate.isPublicRepositoryName(repositoryName);
        }

        @Override
        public boolean exists(String repositoryName) {
            return delegate.exists(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> find(String repositoryName) {
            virtualThread.set(Thread.currentThread().isVirtual());
            handled.countDown();
            return delegate.find(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> create(String repositoryName) {
            return delegate.create(repositoryName);
        }
    }

    private static final class ConnectionFailureLogCapture
            extends AppenderBase<ILoggingEvent>
            implements AutoCloseable {
        private final Logger logger =
                (Logger) LoggerFactory.getLogger(GitNativeTransportService.class);
        private final Level previousLevel;
        private final boolean previousAdditive;
        private final AtomicBoolean connectionFailure = new AtomicBoolean();
        private final CountDownLatch connectionFailureLogged = new CountDownLatch(1);

        private ConnectionFailureLogCapture() {
            previousLevel = logger.getLevel();
            previousAdditive = logger.isAdditive();
            logger.setLevel(Level.WARN);
            logger.setAdditive(false);
            start();
            logger.addAppender(this);
        }

        @Override
        protected void append(ILoggingEvent event) {
            if ("Native Git connection failed".equals(event.getFormattedMessage())) {
                connectionFailure.set(true);
                connectionFailureLogged.countDown();
            }
        }

        private boolean awaitConnectionFailure(Duration timeout) throws InterruptedException {
            return connectionFailureLogged.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        private boolean hasConnectionFailure() {
            return connectionFailure.get();
        }

        @Override
        public void close() {
            logger.detachAppender(this);
            stop();
            logger.setLevel(previousLevel);
            logger.setAdditive(previousAdditive);
        }
    }

}
