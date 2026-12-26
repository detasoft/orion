package pro.deta.orion.component;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.ConfigurationBootstrap;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.decision.DecisionRegistry;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.git.s3.ConfiguredNativeGitRepositoryFactory;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.internal.ChangeMetadata;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.EventListeners;
import pro.deta.orion.util.OrionUtils;
import pro.deta.orion.util.VcRevision;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitConfigurationTest {
    @Test
    void removingThePublicAliasKeepsTheEditorAndItsSubscriptionAlive(@TempDir Path directory) throws Exception {
        try (Git ignored = Git.init().setDirectory(directory.toFile()).setBare(true).setInitialBranch("main").call();
                OrionTestRuntime runtime = new OrionTestRuntime()) {
            ConfiguredNativeGitRepositoryFactory configured = new ConfiguredNativeGitRepositoryFactory(
                    NativeGitRepositoryBackend.inMemory(runtime.events()), new S3Transport(), runtime.events());
            NativeGitRepositoryFactory factory = NativeGitRepositoryFactory.bootstrap(configured, Map.of());
            runtime.own(factory.provider());
            BootstrapSourceConfig source = new BootstrapSourceConfig();
            source.setLocation("git+" + directory.toUri());
            source.setPath("orion.xml");
            GitFile file = factory.resolveBootstrap(NativeGitRepositoryFactory.CONFIGURATION_SOURCE, source, true)
                    .orElseThrow();
            BlobOrionConfigurationStorage storage = ConfigurationBootstrap.storage(file);
            runtime.own(storage);
            GitProxyBinding binding = new GitProxyBinding(new RemoteAlias("bootstrap"),
                    new GitProxyBinding.Bootstrap(), null);
            OrionDocument published = new OrionDocument(new OrionDocument.SystemConfiguration(
                    new AccessControl(), Optional.empty(), List.of(), List.of(binding), List.of(),
                    List.of(), List.of()), List.of());
            VcRevision.Stored first = storage.save(new VcRevision.Absent(), published, ChangeMetadata.EMPTY);
            runtime.awaitEvents();
            OrionKeyMaterial keys = OrionKeyMaterial.unavailable();
            OrionConfigurationEditor editor = new OrionConfigurationEditor(storage, keys, runtime.events());
            editor.onStart();
            runtime.own(editor::onStop);
            ConfigurationSecrets secrets = OrionRuntimeModule.configurationSecrets(editor, keys);
            DecisionRegistry decisions = new DecisionRegistry(10, Runnable::run, (actor, scope) -> true);
            runtime.own(decisions);
            GitConfiguration git = OrionRuntimeModule.gitConfiguration(configured, factory, secrets, editor,
                    runtime.executor(), OrionRuntimeModule.connectionFailures(decisions),
                    OrionRuntimeModule.proxyHostKeyDecisions(editor, record -> { }));
            runtime.own(git);
            git.start();
            assertThat(factory.applied(first)).isTrue();
            String alias = binding.publicRepositoryName();
            NativeGitRepository handle = factory.provider().openForWrite(alias).valueOrFailure("public alias");
            GitFile publicFile = new GitFile(factory.provider(), handle.ref("main"), "orion.xml");
            VcRevision.Stored second;
            try (BlobOrionConfigurationStorage external = ConfigurationBootstrap.storage(publicFile)) {
                second = external.save(first, OrionDocument.withAccessControl(new AccessControl()),
                        ChangeMetadata.EMPTY);
                assertThat(OrionUtils.waitForCondition(() -> factory.applied(second))).isTrue();
            }
            assertThat(factory.provider().openForRead(alias).isFailure()).isTrue();
            assertThatThrownBy(handle::refs).isInstanceOf(IllegalStateException.class);
            VcRevision.Stored third = storage.save(second, published, ChangeMetadata.EMPTY);
            assertThat(OrionUtils.waitForCondition(() -> factory.applied(third))).isTrue();
            assertThat(editor.current().revision()).isEqualTo(third);
            assertThat(factory.provider().openForRead(alias).isFailure()).isFalse();
        }
    }

    @Test
    void subscribesBeforeFirstApplicationAndIgnoresQueuedWorkAfterShutdown() {
        EventListeners<Integer> events = new EventListeners<>();
        ArrayDeque<Runnable> queue = new ArrayDeque<>();
        AtomicInteger calls = new AtomicInteger();
        try (GitConfiguration git = new GitConfiguration(
                listener -> events.subscribe(ignored -> listener.run()), queue::add, () -> {
                    if (calls.incrementAndGet() == 1) events.publish(2);
                })) {
            git.start();
            assertThat(calls).hasValue(1);
            queue.remove().run();
            assertThat(calls).hasValue(2);
            events.publish(3);
        }
        queue.remove().run();
        events.publish(4);
        assertThat(queue).isEmpty();
        assertThat(calls).hasValue(2);
    }

    @Test
    void failedFirstApplicationClosesTheSubscriptionAndFailsStartup() {
        EventListeners<Integer> events = new EventListeners<>();
        ArrayDeque<Runnable> queue = new ArrayDeque<>();
        GitConfiguration git = new GitConfiguration(listener -> events.subscribe(ignored -> listener.run()),
                queue::add, () -> { throw new IllegalStateException("invalid route"); });
        assertThatThrownBy(git::start).hasMessage("invalid route");
        events.publish(2);
        assertThat(queue).isEmpty();
        assertThat(git.isRunning()).isFalse();
    }
}
