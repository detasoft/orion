package pro.deta.orion.component;

import pro.deta.orion.git.GitConfiguration;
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
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.proxy.GitProxyConfiguration;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;
import pro.deta.orion.git.nativestorage.GitRepositories;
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
            GitStorage sourceStorage = GitStorage.inMemory(runtime.events());
            S3Transport transport = new S3Transport();
            runtime.own(transport);
            GitRepositories repositories = new GitRepositories();
            GitRepositoryFactory factory = new GitRepositoryFactory(sourceStorage, Map.of());
            runtime.own(factory);
            runtime.own(repositories);
            BootstrapSourceConfig source = new BootstrapSourceConfig();
            source.setLocation("git+" + directory.toUri());
            source.setPath("orion.xml");
            GitFile file = factory.initializeBootstrap(
                    BootstrapSource.CONFIGURATION, source, repositories).orElseThrow();
            BlobOrionConfigurationStorage storage = ConfigurationBootstrap.storage(file);
            runtime.own(storage);
            GitProxyBinding binding = new GitProxyBinding(new RemoteAlias("bootstrap"),
                    new GitProxyBinding.Bootstrap(), null);
            OrionDocument published = new OrionDocument(new OrionDocument.SystemConfiguration(
                    new AccessControl(), Optional.empty(), List.of(), List.of(binding), List.of(),
                    List.of(), List.of()), List.of());
            VcRevision.Stored first = storage.save(new VcRevision.Absent(), published, ChangeMetadata.EMPTY);
            runtime.awaitEvents();
            OrionKeyMaterial keys = new OrionKeyMaterial();
            OrionConfigurationEditor editor = new OrionConfigurationEditor(storage, keys, runtime.events());
            editor.onStart();
            runtime.own(editor::onStop);
            ConfigurationSecrets secrets = OrionRuntimeModule.configurationSecrets(editor, keys);
            DecisionRegistry decisions = new DecisionRegistry(10, Runnable::run, (actor, scope) -> true);
            runtime.own(decisions);
            GitProxyConfiguration proxies = OrionRuntimeModule.gitProxyConfiguration(factory, repositories);
            GitConfiguration git = OrionRuntimeModule.gitConfiguration(
                    OrionRuntimeModule.gitProjects(factory, repositories, transport, runtime.events(), secrets),
                    proxies, secrets, editor,
                    runtime.executor(), OrionRuntimeModule.connectionFailures(decisions),
                    OrionRuntimeModule.proxyHostKeyDecisions(editor, record -> { }));
            runtime.own(git);
            git.start();
            assertThat(proxies.applied(first)).isTrue();
            String alias = binding.publicRepositoryName();
            NativeGitRepository handle = repositories.find(alias).valueOrFailure("public alias");
            GitFile publicFile = handle.ref("main").file("orion.xml");
            CommitId firstId = new CommitId(first.value());
            byte[] original = publicFile.read(firstId);
            VcRevision.Stored second;
            try (BlobOrionConfigurationStorage external = ConfigurationBootstrap.storage(publicFile)) {
                second = external.save(first, OrionDocument.withAccessControl(new AccessControl()),
                        ChangeMetadata.EMPTY);
                assertThat(OrionUtils.waitForCondition(() -> proxies.applied(second))).isTrue();
                assertThatThrownBy(() -> publicFile.read(firstId)).isInstanceOf(IllegalStateException.class);
                assertThat(file.read(firstId)).isEqualTo(original);
            }
            assertThat(repositories.find(alias).isFailure()).isTrue();
            assertThatThrownBy(handle::refs).isInstanceOf(IllegalStateException.class);
            VcRevision.Stored third = storage.save(second, published, ChangeMetadata.EMPTY);
            assertThat(OrionUtils.waitForCondition(() -> proxies.applied(third))).isTrue();
            assertThat(editor.current().revision()).isEqualTo(third);
            assertThatThrownBy(() -> publicFile.read(firstId)).isInstanceOf(IllegalStateException.class);
            GitFile reopened = repositories.find(alias).valueOrFailure("republished")
                    .ref("main").file("orion.xml");
            assertThat(reopened.read(firstId)).isEqualTo(original);
        }
    }

    @Test
    void subscribesBeforeFirstApplicationAndIgnoresQueuedWorkAfterShutdown() {
        EventListeners<Integer> events = new EventListeners<>();
        ArrayDeque<Runnable> queue = new ArrayDeque<>();
        AtomicInteger registrations = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        try (GitConfiguration git = new GitConfiguration(
                listener -> events.subscribe(ignored -> listener.run()), queue::add,
                registrations::incrementAndGet, () -> {
                    assertThat(registrations).hasValue(calls.get() + 1);
                    if (calls.incrementAndGet() == 1) events.publish(2);
                })) {
            git.start();
            assertThat(registrations).hasValue(2);
            assertThat(calls).hasValue(1);
            queue.remove().run();
            assertThat(registrations).hasValue(2);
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
                queue::add, () -> { }, () -> { throw new IllegalStateException("invalid route"); });
        assertThatThrownBy(git::start).hasMessage("invalid route");
        events.publish(2);
        assertThat(queue).isEmpty();
        assertThat(git.isRunning()).isFalse();
    }
}
