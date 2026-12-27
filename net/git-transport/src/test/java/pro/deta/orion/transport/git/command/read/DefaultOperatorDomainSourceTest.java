package pro.deta.orion.transport.git.command.read;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.integration.git.FileTestSupport;
import pro.deta.orion.git.nativestorage.GitStorage;
import org.junit.jupiter.api.Test;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.lifecycle.state.AggregateStateMachine;
import pro.deta.orion.lifecycle.state.StateMachine;
import pro.deta.orion.lifecycle.state.StateMachineDefinition;
import pro.deta.orion.util.Result;

import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.id.RefId;

import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultOperatorDomainSourceTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void snapshotsRepositoriesWithStablePathSafeIdsAndOriginalNames() {
        GitRepositories provider = FileTestSupport.projects(
                GitStorage.inMemory(testRuntime.events()), "internal/configuration", "demo");
        provider.create("internal/configuration");
        provider.create("demo");
        DefaultOperatorDomainSource source = source(provider, emptyRuntime(), () -> resources());

        OperatorQueryResult.AvailableSnapshot<OperatorDomainViews.RepositoryView> result =
                availableSnapshot(source.repositories());

        assertThat(result.value()).containsExactly(
                new OperatorDomainViews.RepositoryView(
                        "demo", Optional.of("demo"), "demo",
                        new Head.Symbolic(new RefId("refs/heads/main")), 0, Optional.empty()),
                new OperatorDomainViews.RepositoryView(
                        "internal%2Fconfiguration",
                        Optional.empty(),
                        "internal/configuration",
                        new Head.Symbolic(new RefId("refs/heads/main")),
                        0,
                        Optional.empty()));
    }

    @Test
    void readsCurrentSymbolicAndDetachedHeadFromTheIndex() throws Exception {
        try (GitRepositories provider = FileTestSupport.projects(
                GitStorage.inMemory(testRuntime.events()), "demo")) {
            NativeGitRepository repository = provider.create("demo").valueOrFailure("repository");
            DefaultOperatorDomainSource source = source(provider, emptyRuntime(), () -> resources());
            Head symbolic = new Head.Symbolic(new RefId("refs/heads/trunk"));
            Head detached = new Head.Detached(new CommitId("1234567890abcdef1234567890abcdef12345678"));
            for (Head head : List.of(symbolic, detached)) {
                repository.index().withAccess(index -> {
                    index.updateHead(head);
                    index.apply();
                    return null;
                });
                assertThat(availableSnapshot(source.repositories()).value())
                        .extracting(OperatorDomainViews.RepositoryView::head)
                        .containsExactly(head);
            }
        }
    }

    @Test
    void returnsOneFailureInsteadOfAPartialRepositorySnapshot() {
        GitRepositories provider = new GitRepositories() {
        @Override
        public void close() {

            }

            @Override
            public List<String> registeredProjects() {
                return List.of("available", "broken");
            }

            @Override
            public boolean exists(String repositoryName) {
                return true;
            }

            @Override
            public Result<NativeGitRepository> find(String repositoryName) {
                if (repositoryName.equals("broken")) {
                    return new Result.Failure<>(Result.FailureCode.GENERAL, "sensitive detail");
                }
                return GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse(repositoryName));
            }

            @Override
            public Result<NativeGitRepository> create(String repositoryName) {
                throw new UnsupportedOperationException();
            }
        };

        OperatorQueryResult<List<OperatorDomainViews.RepositoryView>> result =
                source(provider, emptyRuntime(), DefaultOperatorDomainSourceTest::resources).repositories();

        assertThat(result).isInstanceOf(OperatorQueryResult.Failed.class);
        assertThat(result.toString()).doesNotContain("sensitive detail", "available");
    }

    @Test
    void providesMetricsAndRecursivelySortedLifecycleServices() {
        StateMachine zeta = StateMachineDefinition.define().name("Zeta Service").build().newStateMachine();
        StateMachine alpha = StateMachineDefinition.define().name("Alpha Service").build().newStateMachine();
        AggregateStateMachine runtime = new AggregateStateMachine(StateMachineDefinition.define()
                .name("Runtime Service")
                .child("zeta", zeta)
                .child("alpha", alpha)
                .build());
        DefaultOperatorDomainSource source =
                source(
                        FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "demo"),
                        runtime,
                        DefaultOperatorDomainSourceTest::resources);

        assertThat(availableValue(source.systemResources()).value()).isEqualTo(resources());
        assertThat(availableSnapshot(source.services()).value())
                .extracting(OperatorDomainViews.ServiceView::id)
                .containsExactly("Runtime%20Service", "Runtime%20Service.alpha", "Runtime%20Service.zeta");
        assertThat(availableSnapshot(source.services()).value())
                .extracting(OperatorDomainViews.ServiceView::name)
                .containsExactly("Runtime Service", "Alpha Service", "Zeta Service");
    }

    @Test
    void lifecycleIdsDistinguishDottedKeysFromNestedKeys() {
        StateMachine nested = StateMachineDefinition.define()
                .name("nested")
                .child("bar", StateMachineDefinition.define().name("bar").build().newStateMachine())
                .build()
                .newStateMachine();
        AggregateStateMachine runtime = new AggregateStateMachine(StateMachineDefinition.define()
                .name("runtime")
                .child("foo", nested)
                .child("foo.bar", StateMachineDefinition.define().name("dotted").build().newStateMachine())
                .build());

        assertThat(availableSnapshot(source(
                FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "demo"),
                runtime,
                DefaultOperatorDomainSourceTest::resources).services()).value())
                .extracting(OperatorDomainViews.ServiceView::id)
                .containsExactly("runtime", "runtime.foo", "runtime.foo%2Ebar", "runtime.foo.bar");
    }

    @Test
    void lifecycleSnapshotUsesExactDirectChildrenAcrossRecursiveNameCollisions() {
        StateMachine nestedCollision = StateMachineDefinition.define()
                .name("nested-collision")
                .build()
                .newStateMachine();
        StateMachine branch = StateMachineDefinition.define()
                .name("branch")
                .child("target", nestedCollision)
                .build()
                .newStateMachine();
        StateMachine directTarget = StateMachineDefinition.define()
                .name("direct-target")
                .build()
                .newStateMachine();
        StateMachine sameAsRootName = StateMachineDefinition.define()
                .name("same-as-root-name")
                .build()
                .newStateMachine();
        AggregateStateMachine runtime = new AggregateStateMachine(StateMachineDefinition.define()
                .name("runtime")
                .child("branch", branch)
                .child("target", directTarget)
                .child("runtime", sameAsRootName)
                .build());

        assertThat(availableSnapshot(source(
                FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "demo"),
                runtime,
                DefaultOperatorDomainSourceTest::resources).services()).value())
                .extracting(OperatorDomainViews.ServiceView::id, OperatorDomainViews.ServiceView::name)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("runtime", "runtime"),
                        org.assertj.core.groups.Tuple.tuple("runtime.branch", "branch"),
                        org.assertj.core.groups.Tuple.tuple("runtime.branch.target", "nested-collision"),
                        org.assertj.core.groups.Tuple.tuple("runtime.runtime", "same-as-root-name"),
                        org.assertj.core.groups.Tuple.tuple("runtime.target", "direct-target"));
    }

    @Test
    void leavesUnfinishedDomainSourcesExplicitlyUnavailable() {
        DefaultOperatorDomainSource source = source(
                FileTestSupport.projects(GitStorage.inMemory(testRuntime.events()), "demo"),
                emptyRuntime(),
                DefaultOperatorDomainSourceTest::resources);

        assertThat(source.organizations()).isEqualTo(new OperatorQueryResult.Unavailable<>("organization"));
        assertThat(source.organizationUsers("org"))
                .isEqualTo(new OperatorQueryResult.Unavailable<>("organization"));
        assertThat(source.organizationRepositories("org"))
                .isEqualTo(new OperatorQueryResult.Unavailable<>("organization"));
        assertThat(source.sessions()).isEqualTo(new OperatorQueryResult.Unavailable<>("session"));
        assertThat(source.proxies()).isEqualTo(new OperatorQueryResult.Unavailable<>("proxy"));
    }

    private static DefaultOperatorDomainSource source(
            GitRepositories provider,
            AggregateStateMachine runtime,
            RuntimeMetrics metrics) {
        return new DefaultOperatorDomainSource(provider, runtime, metrics);
    }

    private static AggregateStateMachine emptyRuntime() {
        return new AggregateStateMachine(StateMachineDefinition.define().name("runtime").build());
    }

    private static OperatorDomainViews.SystemResourceView resources() {
        return new OperatorDomainViews.SystemResourceView(8, 100, 200, 300);
    }

    @SuppressWarnings("unchecked")
    private static <T> OperatorQueryResult.AvailableSnapshot<T> availableSnapshot(
            OperatorQueryResult<List<T>> result) {
        assertThat(result).isInstanceOf(OperatorQueryResult.AvailableSnapshot.class);
        return (OperatorQueryResult.AvailableSnapshot<T>) result;
    }

    @SuppressWarnings("unchecked")
    private static <T extends OperatorQueryResult.ScalarValue>
            OperatorQueryResult.AvailableValue<T> availableValue(OperatorQueryResult<T> result) {
        assertThat(result).isInstanceOf(OperatorQueryResult.AvailableValue.class);
        return (OperatorQueryResult.AvailableValue<T>) result;
    }
}
