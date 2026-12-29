package pro.deta.orion.transport.http;

import org.junit.jupiter.api.Test;
import pro.deta.orion.acme.HttpsCertificateActivated;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.KeyMaterialChanged;
import pro.deta.orion.internal.OrionExecutor;
import pro.deta.orion.internal.OrionThreadFactory;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.schema.orion.v2.OrionDocument;

import pro.deta.orion.test.integration.TestConfiguration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.ArrayList;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.assertj.core.api.Assertions.assertThat;

class JettyHTTPServerStateMachineTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime events =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void stateMachineDefinitionComesFromGenericServiceAdapter() {
        TestConfiguration desiredState = new TestConfiguration(events);
        desiredState.publish(new OrionDocument(
                new OrionDocument.SystemConfiguration(new AccessControl(), Optional.empty(), List.of(), List.of(), List.of(),
                List.of(), List.of()),
                List.of()), Optional.of("test-revision"));
        JettyHTTPServer server =
                new JettyHTTPServer(
                        new BootstrapConfiguration(),
                        desiredState.editor(),
                        new OrionKeyMaterial(),
                        null,
                        null,
                        null);
        JettyHTTPServerStateMachine machine = new JettyHTTPServerStateMachine(() -> server,
                () -> { throw new AssertionError(); }, events.unstartedEvents(), events.executor());

        assertEquals("http", machine.stateMachine().name());
        assertEquals(Set.of(machine.startAction().id(), machine.stopAction().id()), machine.stateMachine().availableActions());
    }

    @Test
    void acceptsAnActivatedCertificateOnlyForTheSnapshotOfItsOwnEditor() {
        OrionDocument document = OrionDocument.withAccessControl(new AccessControl());
        TestConfiguration own = new TestConfiguration(events);
        TestConfiguration other = new TestConfiguration(events);
        own.publish(document, Optional.of("same"));
        other.publish(document, Optional.of("same"));
        assertThat(other.editor().current()).isEqualTo(own.editor().current())
                .isNotSameAs(own.editor().current());
        JettyHTTPServer server = new JettyHTTPServer(
                new BootstrapConfiguration(), own.editor(), new OrionKeyMaterial(), null, null, null);
        KeyMaterialId identity = new KeyMaterialId("https-identity-v1", 2);

        assertThat(server.offerActivatedCertificate(
                new HttpsCertificateActivated(other.editor().current(), identity, Optional.empty()))).isFalse();
        assertThat(server.offerActivatedCertificate(
                new HttpsCertificateActivated(own.editor().current(), identity, Optional.empty()))).isTrue();
    }

    @Test
    void retriesActivationAndCancelsOnlyItsOwnFutureOnStop() throws Exception {
        try (RecordingScheduler scheduler = new RecordingScheduler();
                GitProjectConfiguration repositories =
                        GitProjectConfiguration.forTests(GitStorage.inMemory(events.events()))) {
            AtomicInteger attempts = new AtomicInteger();
            JettyHTTPServer server = new JettyHTTPServer(
                    new BootstrapConfiguration(), null, new OrionKeyMaterial(), null, null, null) {
                private boolean running;

                @Override public void onStart() { running = true; }
                @Override public void onStop() { running = false; }
                @Override public boolean isEnabled() { return true; }
                @Override public boolean isRunning() { return running; }
                @Override boolean usesKeyMaterialResources(Set<String> resources) {
                    return resources.contains("https");
                }
                @Override void reloadHttpsCertificate() {
                    if (attempts.incrementAndGet() == 1) throw new IllegalStateException("Activation failed");
                }
            };
            GitPackCleanupTask cleanup = new GitPackCleanupTask(repositories);
            JettyHTTPServerStateMachine machine = new JettyHTTPServerStateMachine(
                    () -> server, () -> cleanup, events.events(), scheduler);
            assertThat(machine.start().failed()).isFalse();
            try {
                events.events().publishAndWait(KeyMaterialChanged.class,
                        new KeyMaterialChanged(Set.of("acme-account")));
                assertThat(scheduler.tasks).isEmpty();
                assertThat(attempts).hasValue(0);
                events.events().publishAndWait(KeyMaterialChanged.class,
                        new KeyMaterialChanged(Set.of("https")));
                assertThat(scheduler.tasks).hasSize(1);
                assertThat(scheduler.tasks.getFirst().delay()).isZero();
                scheduler.tasks.getFirst().command().run();
                assertThat(scheduler.tasks).hasSize(2);
                Scheduled retry = scheduler.tasks.getLast();
                assertThat(retry.delay()).isEqualTo(60);
                assertThat(retry.unit()).isEqualTo(TimeUnit.SECONDS);
                events.events().publishAndWait(KeyMaterialChanged.class,
                        new KeyMaterialChanged(Set.of("acme-account")));
                assertThat(scheduler.tasks).hasSize(2);
                assertThat(retry.future().isCancelled()).isFalse();
                retry.command().run();
                assertThat(attempts).hasValue(2);
            } finally {
                assertThat(machine.stop().failed()).isFalse();
            }
            assertThat(scheduler.tasks.getLast().future().isCancelled()).isTrue();
            events.events().publishAndWait(KeyMaterialChanged.class, new KeyMaterialChanged(Set.of("https")));
            assertThat(scheduler.tasks).hasSize(2);
            assertThat(scheduler.submit(() -> "still running").get(5, TimeUnit.SECONDS))
                    .isEqualTo("still running");
        }
    }

    private record Scheduled(Runnable command, long delay, TimeUnit unit, ScheduledFuture<?> future) {}

    private static final class RecordingScheduler extends OrionExecutor {
        private final List<Scheduled> tasks = new ArrayList<>();

        private RecordingScheduler() {
            super(2, new OrionThreadFactory());
        }

        @Override
        public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledFuture<?> future = super.schedule(command, 1, TimeUnit.DAYS);
            tasks.add(new Scheduled(command, delay, unit, future));
            return future;
        }
    }
}
