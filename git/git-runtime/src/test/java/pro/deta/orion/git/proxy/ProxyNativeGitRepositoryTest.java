package pro.deta.orion.git.proxy;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.decision.DecisionAction;
import pro.deta.orion.decision.DecisionRegistry;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.PrincipalAddress;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.util.Result;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import pro.deta.orion.test.integration.git.FileTestSupport;

class ProxyNativeGitRepositoryTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void rejectedUpstreamCasDoesNotAdvanceLocalRef() throws Exception {
        BootstrapGitLocation location = fileLocation();
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse(location.proxyName())).valueOrFailure("create proxy");
        FileTestSupport.initialize(repository, location.refName());
        try (GitFileAccess fileAccess =
                repository.ref(location.refName()).open()) {
            fileAccess.entry("orion.xml").write("first".getBytes());
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
            repository.ref(location.refName()).update(fileAccess.baseRevision(), commit);
        }

        String oldId = repository.refs().get(location.refName());
        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, location.refName(),
                "second", VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("orion.xml").write("second".getBytes());
            return null;
        });
        AtomicInteger refreshes = new AtomicInteger();
        ProxyNativeGitRepository proxy = new ProxyNativeGitRepository(repository.name(), location, repository,
                new BootstrapGitTransportFactory(new BootstrapSecretResolver(Map.of()), ignored -> List.of()),
                mock(NativeBootstrapGitFetcher.class, ProxyFixture.fetching(
                        (loc, transport, target) -> refreshes.incrementAndGet())),
                mock(NativeBootstrapGitPusher.class, ProxyFixture.pushing(
                        (loc, transport, target, received, updates, atomic) ->
                                Collections.nCopies(updates.size(), false))));

        List<RefUpdateResult> results = proxy.publishReceivedPack(
                ingest(repository, update),
                update.refUpdates(),
                true);

        assertThat(refreshes).hasValue(1);
        assertThat(results).extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
        assertThat(proxy.updateRef(update.refUpdates().getFirst()).status())
                .isEqualTo(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
        assertThat(refreshes).hasValue(2);
        assertThat(repository.refs()).containsEntry(location.refName(), oldId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void fetchAndPushFailuresReachTheSameDecisionHandlerWithoutChangingRefs(boolean failFetch) throws Exception {
        BootstrapGitLocation source = fileLocation();
        GitProxyBinding binding = new GitProxyBinding(new RemoteAlias("upstream"),
                new GitProxyBinding.Direct(source.remoteUri(), source.credentialKind(), Optional.empty(),
                        Optional.empty()), source.refName());
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                Optional.empty(), List.of(), List.of(binding), List.of(),
                List.of(), List.of()), List.of());
        BootstrapGitLocation location = BootstrapGitLocation.persistent(binding, document.system());
        NativeGitRepository repository = GitStorage.inMemory(testRuntime.events())
                .create(RepositoryName.parse(location.proxyName())).valueOrFailure("create proxy");
        FileTestSupport.initialize(repository, location.refName());
        try (GitFileAccess fileAccess =
                repository.ref(location.refName()).open()) {
            fileAccess.entry("file").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
            repository.ref(location.refName()).update(fileAccess.baseRevision(), commit);
        }

        String previous = repository.refs().get(location.refName());
        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, location.refName(),
                "second", VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("file").write(new byte[]{2});
            return null;
        });
        IOException origin = new IOException("connection rejected");
        PrincipalAddress actor = PrincipalAddress.parse("system/operator");
        try (DecisionRegistry registry = new DecisionRegistry(1, Runnable::run, (principal, scope) -> true)) {
            Decision decision = new Decision(binding.alias(), Optional.empty(), "Confirm connection", "",
                    List.of(new DecisionAction("Trust", false, principal -> Result.of(null))));
            DecisionRequiredException required = new DecisionRequiredException(decision, origin);
            BootstrapGitTransportFactory factory = new BootstrapGitTransportFactory(
                    pro.deta.orion.git.client.GitCredentials::none, null,
                    new ConnectionFailureHandler(registry), null);
            AtomicInteger publications = new AtomicInteger();
            ProxyNativeGitRepository runtime = new ProxyNativeGitRepository(
                    repository.name(), location, repository, factory,
                    mock(NativeBootstrapGitFetcher.class, ProxyFixture.fetching(
                            (selected, transport, target) -> { if (failFetch) throw required; })),
                    mock(NativeBootstrapGitPusher.class, ProxyFixture.pushing(
                            (selected, transport, target, received, updates, atomic) -> {
                                publications.incrementAndGet();
                                throw required;
                            })));
            Optional<PackChecksum> pack = ingest(repository, update);
            assertThatThrownBy(() -> runtime.publishReceivedPack(pack, update.refUpdates(), true))
                    .isInstanceOf(BootstrapGitProxyException.class)
                    .satisfies(failure -> {
                        assertThat(failure.getCause()).isInstanceOf(DecisionRequiredException.class);
                        assertThat(failure.getCause().getCause()).isSameAs(required);
                    });
            assertThat(registry.list(actor)).containsExactly(decision.request());
            assertThat(publications).hasValue(failFetch ? 0 : 1);
            assertThat(repository.refs()).containsEntry(location.refName(), previous);
            assertThat(runtime.syncObservation().status())
                    .isEqualTo(GitProxyConfiguration.SyncStatus.UNAVAILABLE);
        }
    }

    private static BootstrapGitLocation fileLocation() {
        BootstrapSourceConfig config = new BootstrapSourceConfig();
        config.setLocation("git+file:///upstream.git?ref=main");
        config.setPath("orion.xml");
        config.setAuth(Map.of());
        return BootstrapGitLocation.parse(config);
    }

    private static Optional<PackChecksum> ingest(
            NativeGitRepository repository, FileTestSupport.Prepared update) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(update.pack()))) {
            return Optional.of(repository.ingestAndPublish(input).packChecksum());
        }
    }
}
