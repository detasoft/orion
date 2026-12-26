package pro.deta.orion.config;

import org.junit.jupiter.api.Test;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.internal.ChangeMetadata;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.Subscription;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionConfigurationEditorTest {
    @Test
    void signalsOnlyAcceptedChangesOutsideTheEditorLock() {
        try (Fixture fixture = new Fixture()) {
            fixture.editor.onStart();
            List<VcRevision> accepted = new ArrayList<>();
            OrionDocumentRevision updated = snapshot("updated");
            try (Subscription ignored = fixture.editor.onRevision(() -> {
                assertThat(Thread.holdsLock(fixture.editor)).isFalse();
                accepted.add(fixture.editor.current().revision());
            })) {
                fixture.events.publishAndWait(fixture.storage, new ConfigurationChanged(fixture.storage, updated));
                fixture.events.publishAndWait(fixture.storage, new ConfigurationChanged(fixture.storage, updated));
            }
            fixture.events.publishAndWait(fixture.storage,
                    new ConfigurationChanged(fixture.storage, snapshot("later")));
            assertThat(accepted).containsExactly(updated.revision());
        }
    }

    @Test
    void loadsAndObservesConfigurationWithoutAnAclService() {
        try (Fixture fixture = new Fixture()) {
            fixture.editor.onStart();
            assertThat(fixture.editor.current()).isSameAs(fixture.storage.snapshot);
            OrionDocumentRevision updated = snapshot("updated");
            fixture.storage.snapshot = updated;
            fixture.events.publishAndWait(fixture.storage, new ConfigurationChanged(fixture.storage, updated));
            assertThat(fixture.editor.current()).isSameAs(updated);
            assertThat(fixture.editor.status().activeRevision()).contains("updated");
        }
    }

    @Test
    void observesAChangePublishedDuringTheInitialRead() {
        try (Fixture fixture = new Fixture()) {
            OrionDocumentRevision updated = snapshot("during-startup");
            fixture.storage.afterLoad = () -> {
                fixture.storage.snapshot = updated;
                fixture.events.publish(fixture.storage, new ConfigurationChanged(fixture.storage, updated));
            };
            fixture.editor.onStart();
            fixture.runtime.awaitEvents();
            assertThat(fixture.editor.current()).isSameAs(updated);
        }
    }

    @Test
    void ignoresOtherStorageAndEventsAfterStopping() {
        try (Fixture fixture = new Fixture()) {
            fixture.editor.onStart();
            OrionDocumentRevision initial = fixture.editor.current();
            MemoryStorage other = new MemoryStorage(fixture.events);
            fixture.events.publishAndWait(other, new ConfigurationChanged(other, snapshot("other")));
            assertThat(fixture.editor.current()).isSameAs(initial);
            fixture.editor.onStop();
            fixture.events.publishAndWait(fixture.storage,
                    new ConfigurationChanged(fixture.storage, snapshot("after-stop")));
            assertThat(fixture.editor.current()).isSameAs(initial);
            assertThat(fixture.editor.isRunning()).isFalse();
        }
    }

    @Test
    void retainsLastValidConfigurationWhenDecodedDocumentCannotBeValidated() {
        try (Fixture fixture = new Fixture()) {
            fixture.editor.onStart();
            OrionDocumentRevision initial = fixture.editor.current();
            OrionDocument document = OrionDocument.withAccessControl(new AccessControl());
            OrionDocument.SystemConfiguration system = document.system();
            OrionDocument invalid = new OrionDocument(new OrionDocument.SystemConfiguration(
                    system.accessControl(), system.https(),
                    List.of(new ConfigurationSecret("invalid", "not-an-envelope")),
                    system.proxies(), system.connections(), system.oidcProviders(), system.invitations()),
                    document.organizations());
            fixture.storage.snapshot = new OrionDocumentRevision(Result.of(invalid), new VcRevision.Stored("bad"));
            fixture.events.publishAndWait(fixture.storage,
                    new ConfigurationChanged(fixture.storage, fixture.storage.snapshot));
            assertThat(fixture.editor.current()).isSameAs(initial);
            assertThat(fixture.editor.status().storedRevision()).contains("bad");
            assertThat(fixture.editor.status().validation()).isEqualTo("invalid");
        }
    }

    @Test
    void missingDocumentKeepsItsRevisionAndBecomesCurrentOnlyAfterSaving() {
        try (Fixture fixture = new Fixture()) {
            fixture.storage.snapshot = new OrionDocumentRevision(
                    new Result.Failure<>(Result.FailureCode.NOT_FOUND), new VcRevision.Stored("existing-branch"));
            fixture.editor.onStart();
            assertThat(fixture.editor.isRunning()).isTrue();
            assertThat(fixture.editor.isInitialized()).isFalse();
            assertThatThrownBy(fixture.editor::current).isInstanceOf(IllegalStateException.class);
            OrionDocumentRevision initial = new OrionDocumentRevision(
                    snapshot("unused").result(), fixture.editor.load().revision());
            OrionConfigurationModification edit = fixture.editor.edit(initial, ChangeMetadata.EMPTY);
            assertThat(fixture.editor.isInitialized()).isFalse();
            edit.apply();
            fixture.runtime.awaitEvents();
            assertThat(fixture.storage.expected).isEqualTo(new VcRevision.Stored("existing-branch"));
            assertThat(fixture.editor.current().revision()).isEqualTo(edit.revision());
        }
    }

    @Test
    void failedStartupClosesSubscriptionAndCanBeRetried() {
        try (Fixture fixture = new Fixture()) {
            fixture.storage.unavailable = true;
            assertThatThrownBy(fixture.editor::onStart).isInstanceOf(IllegalStateException.class);
            assertThat(fixture.editor.isRunning()).isFalse();
            fixture.events.publishAndWait(fixture.storage,
                    new ConfigurationChanged(fixture.storage, snapshot("ignored")));
            assertThat(fixture.editor.isInitialized()).isFalse();
            fixture.storage.unavailable = false;
            fixture.editor.onStart();
            assertThat(fixture.editor.current()).isSameAs(fixture.storage.snapshot);
            OrionConfigurationModification edit = fixture.editor.edit(fixture.editor.current(), ChangeMetadata.EMPTY);
            edit.update(document -> OrionDocument.withAccessControl(new AccessControl()));
            edit.discard();
            assertThat(fixture.editor.current()).isSameAs(fixture.storage.snapshot);
            assertThat(fixture.storage.expected).isNull();
        }
    }

    @Test
    void restartWithAMissingDocumentDoesNotReuseThePreviousConfiguration() {
        try (Fixture fixture = new Fixture()) {
            fixture.editor.onStart();
            fixture.editor.onStop();
            fixture.storage.snapshot = new OrionDocumentRevision(
                    new Result.Failure<>(Result.FailureCode.NOT_FOUND), new VcRevision.Stored("without-file"));
            fixture.editor.onStart();
            assertThat(fixture.editor.isRunning()).isTrue();
            assertThat(fixture.editor.isInitialized()).isFalse();
            assertThat(fixture.editor.load().revision()).isEqualTo(new VcRevision.Stored("without-file"));
        }
    }

    private static OrionDocumentRevision snapshot(String revision) {
        return new OrionDocumentRevision(Result.of(OrionDocument.withAccessControl(new AccessControl())),
                new VcRevision.Stored(revision));
    }

    private static final class Fixture implements AutoCloseable {
        private final OrionTestRuntime runtime = new OrionTestRuntime();
        private final OrionEventManager events = runtime.events();
        private final MemoryStorage storage = new MemoryStorage(events);
        private final OrionConfigurationEditor editor =
                new OrionConfigurationEditor(storage, OrionKeyMaterial.unavailable(), events);

        private Fixture() {
            runtime.own(editor::onStop);
        }

        @Override
        public void close() {
            runtime.close();
        }
    }

    private static final class MemoryStorage implements OrionVersionedConfigurationStorage {
        private final OrionEventManager events;
        private OrionDocumentRevision snapshot = snapshot("initial");
        private VcRevision expected;
        private boolean unavailable;
        private Runnable afterLoad;

        private MemoryStorage(OrionEventManager events) {
            this.events = events;
        }

        @Override
        public OrionDocumentRevision load() {
            if (unavailable) throw new IllegalStateException("Storage is unavailable");
            OrionDocumentRevision read = snapshot;
            if (afterLoad != null) {
                Runnable action = afterLoad;
                afterLoad = null;
                action.run();
            }
            return read;
        }

        @Override
        public OrionDocumentRevision load(VcRevision.Stored revision) {
            return snapshot;
        }

        @Override
        public VcRevision.Stored save(VcRevision expected, OrionDocument document, ChangeMetadata metadata) {
            assertThat(expected).isEqualTo(snapshot.revision());
            this.expected = expected;
            VcRevision.Stored saved = new VcRevision.Stored("saved");
            snapshot = new OrionDocumentRevision(Result.of(document), saved);
            events.publish(this, new ConfigurationChanged(this, snapshot));
            return saved;
        }
    }
}
