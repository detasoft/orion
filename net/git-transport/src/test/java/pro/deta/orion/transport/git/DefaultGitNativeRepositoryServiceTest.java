package pro.deta.orion.transport.git;

import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitStorage;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.transport.git.auth.AuthenticatedRepositoryAccessHook;

import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.util.VcChangeAuthor;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.parser.v2.GitRepositoryContext;
import pro.deta.orion.git.parser.v2.capability.GitCapabilities;
import pro.deta.orion.git.parser.v2.capability.GitCapability;
import pro.deta.orion.git.parser.v2.capability.GitCapabilityValue;
import pro.deta.orion.git.parser.v2.command.FetchCommand;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.GitTransport;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.fetch.FetchNegotiatorIterator;
import pro.deta.orion.git.parser.v2.fetch.FetchPlan;
import pro.deta.orion.git.parser.v2.fetch.FetchRequest;
import pro.deta.orion.git.parser.v2.fetch.NegotiationMessage;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.git.parser.wire.exchange.InitialRequestData;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.util.Result;

import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static pro.deta.orion.git.parser.v2.data.RefUpdateResult.Status.*;
import static pro.deta.orion.transport.git.GitWireTestClient.*;
import pro.deta.orion.test.integration.git.FileTestSupport;

class DefaultGitNativeRepositoryServiceTest implements GitNativeRepositoryAccessHook {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    DefaultGitNativeRepositoryServiceTest() {
        testRuntime.own(provider);
    }

    private GitProjectConfiguration backend = GitProjectConfiguration.forTests(
            GitStorage.inMemory(testRuntime.events()), "demo");
    private GitProjectConfiguration replacement;
    private final List<String> calls = new ArrayList<>();
    private final RecordingProvider provider = new RecordingProvider();
    private final DefaultGitNativeRepositoryService service = new DefaultGitNativeRepositoryService(provider);
    private boolean publicName = true;
    private boolean rejectRead;
    private boolean rejectReceive;
    private boolean rejectUpdates;
    private boolean rejectUnresolvedFetch;
    private boolean rejectFetch;
    private int lookups;
    private int publishCalls;

    @Test
    void rejectsInternalRepositoryBeforeLookupOrCreation() {
        publicName = false;
        for (InitialRequestData request : List.of(request("demo"), receiveRequest("demo"))) {
            assertThatThrownBy(() -> service.open(request, this)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(lookups).isZero();
        assertThat(calls).isEmpty();
        assertThat(backend.exists("demo")).isFalse();
    }

    @Test
    void reportsMissingReadRepositoryWithoutCreatingIt() {
        assertThatThrownBy(() -> service.open(request("demo"), this))
                .isInstanceOf(IOException.class).hasMessageContaining("does not exist");
        assertThat(backend.exists("demo")).isFalse();
        assertThat(calls).containsExactly("read demo");
    }

    @Test
    void opensForReadOnceAfterAuthorization() throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        ObjectId object = repository.writeObject(GitObjectType.BLOB, new byte[]{1});
        try (GitRepositoryContext context = service.open(request("demo"), this)) {
            assertThat(GitObjectRead.exists(context.storage(), context.index(), object)).isTrue();
            assertThat(lookups).isEqualTo(1);
            assertThat(calls).containsExactly("read demo");
        }
        assertThat(repository.readObject(object).orElseThrow().data()).containsExactly((byte) 1);
    }

    @Test
    void rejectedReadDoesNotReachProvider() {
        rejectRead = true;
        assertThatThrownBy(() -> service.open(request("demo"), this)).isInstanceOf(AccessDeniedException.class);
        assertThat(lookups).isZero();
        assertThat(calls).containsExactly("read demo");
    }

    @Test
    void createsReceiveRepositoryAfterReceiveAndCreateHooks() throws Exception {
        service.open(receiveRequest("demo"), this);
        assertThat(backend.exists("demo")).isTrue();
        assertThat(calls).containsExactly("receive demo", "create demo");
    }

    @Test
    void writerCannotCreateARegisteredRepositoryOnFirstPush() throws Exception {
        Grant grant = new Grant("writer", List.of(
                new GrantExpression(GrantKey.REPOSITORY, "demo"),
                new GrantExpression(GrantKey.READ_WRITE, "true")));
        AuthenticatedRepositoryAccessHook hook = new AuthenticatedRepositoryAccessHook(
                SecurityContext.createContext().withUserIdentity(new InternalUserImpl("writer", List.of(grant))));

        assertThat(backend.isRegistered("demo")).isTrue();
        assertThatThrownBy(() -> service.open(receiveRequest("demo"), hook))
                .isInstanceOf(AccessDeniedException.class).hasMessageContaining("repository create");
        assertThat(backend.exists("demo")).isFalse();

        createRepository(backend, "demo");
        try (GitRepositoryContext ignored = service.open(receiveRequest("demo"), hook)) {
            assertThat(backend.exists("demo")).isTrue();
        }
    }

    @Test
    void opensExistingReceiveRepositoryAfterReceiveAndWriteHooks() throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        ObjectId object = repository.writeObject(GitObjectType.BLOB, new byte[]{2});
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            assertThat(GitObjectRead.exists(context.storage(), context.index(), object)).isTrue();
        }
        assertThat(repository.readObject(object).orElseThrow().data()).containsExactly((byte) 2);
        assertThat(calls).containsExactly("receive demo", "write demo");
    }

    @ParameterizedTest
    @CsvSource({
            "refs/tags/v1,false,false", "refs/tags/v1,false,true",
            "refs/tags/v1,true,false", "refs/tags/v1,true,true",
            "refs/notes/commits,false,false", "refs/notes/commits,false,true",
            "refs/notes/commits,true,false", "refs/notes/commits,true,true",
            "refs/custom/review,false,false", "refs/custom/review,false,true",
            "refs/custom/review,true,false", "refs/custom/review,true,true"
    })
    void branchWriterCannotMutateOtherRefsDuringPublication(String refName, boolean delete, boolean atomic)
            throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        if (delete) repository.updateRef(RefUpdate.fromWire(refName, NULL_ID, MAIN_ID));
        Grant grant = new Grant("dev-writer", List.of(
                new GrantExpression(GrantKey.REPOSITORY, "demo"),
                new GrantExpression(GrantKey.READ_WRITE, "true"),
                new GrantExpression(GrantKey.BRANCH, "dev")));
        AuthenticatedRepositoryAccessHook hook = new AuthenticatedRepositoryAccessHook(
                SecurityContext.createContext().withUserIdentity(new InternalUserImpl("writer", List.of(grant))));
        RefUpdate branch = RefUpdate.fromWire("refs/heads/dev", NULL_ID, MAIN_ID);
        RefUpdate other = RefUpdate.fromWire(refName, delete ? MAIN_ID : NULL_ID,
                delete ? NULL_ID : TAG_ID);

        try (GitRepositoryContext context = service.open(receiveRequest("demo"), hook)) {
            List<RefUpdateResult> results = context.publish(Optional.empty(), List.of(branch, other), atomic);

            assertThat(results).extracting(RefUpdateResult::status)
                    .containsExactly(atomic ? ATOMIC_ABORTED : APPLIED, ACCESS_DENIED);
            assertThat(repository.refs().containsKey("refs/heads/dev")).isEqualTo(!atomic);
            if (delete) assertThat(repository.refs()).containsEntry(refName, MAIN_ID);
            else assertThat(repository.refs()).doesNotContainKey(refName);
        }
    }

    @Test
    void rejectedReceiveDoesNotLookUpOrCreateRepository() {
        rejectReceive = true;
        assertThatThrownBy(() -> service.open(receiveRequest("demo"), this)).isInstanceOf(AccessDeniedException.class);
        assertThat(lookups).isZero();
        assertThat(backend.exists("demo")).isFalse();
    }

    @Test
    void authorizesAndRegistersANewProjectBeforeItsFirstPush() throws Exception {
        try (GitStorage storage = GitStorage.inMemory(testRuntime.events());
             GitProjectConfiguration repositories = GitProjectConfiguration.forTests(storage)) {
            DefaultGitNativeRepositoryService transport = new DefaultGitNativeRepositoryService(repositories);
            String name = "acme/dev/new";
            try (GitRepositoryContext ignored = transport.open(receiveRequest(name), this, Optional.empty(), () -> {
                assertThat(calls).containsExactly("receive " + name, "create " + name);
                repositories.bindForTests(Map.of(name, storage));
                return new pro.deta.orion.auth.StorageManagement.Success<>(null);
            })) {
                assertThat(repositories.exists(name)).isTrue();
            }
        }
    }

    @Test
    void failedRegistrationDoesNotCreateStorage() {
        for (pro.deta.orion.auth.StorageManagement.FailureCode code : List.of(
                pro.deta.orion.auth.StorageManagement.FailureCode.DENIED,
                pro.deta.orion.auth.StorageManagement.FailureCode.CONFLICT)) {
            assertThatThrownBy(() -> service.open(receiveRequest("demo"), this, Optional.empty(),
                    () -> new pro.deta.orion.auth.StorageManagement.Failure<>(code, "registration rejected")))
                    .isInstanceOf(code == pro.deta.orion.auth.StorageManagement.FailureCode.DENIED
                            ? AccessDeniedException.class : java.io.IOException.class);
            assertThat(backend.exists("demo")).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void publishesIndependentUpdatesAndAbortsAtomicGroupOnStaleRef(boolean atomic) throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, MAIN_ID));
        FileTestSupport.Prepared prepared = FileTestSupport.prepared(repository, "feature", "update",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("a").write(new byte[]{1});
            return null;
        });
        RefUpdate feature = prepared.refUpdates().getFirst();
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            List<RefUpdateResult> results;
            PackChecksum pack = ingest(repository, prepared.pack());
            results = context.publish(Optional.of(pack), List.of(
                    RefUpdate.fromWire("refs/heads/main", TAG_ID, NULL_ID), feature), atomic);
            assertThat(results).extracting(RefUpdateResult::status)
                    .containsExactly(EXPECTED_OLD_MISMATCH, atomic ? ATOMIC_ABORTED : APPLIED);
            assertThat(repository.refs()).containsEntry("refs/heads/main", MAIN_ID);
            assertThat(repository.refs().containsKey("refs/heads/feature")).isEqualTo(!atomic);
            repository.index().withAccess(access1 -> {
                GitStorageAccess storageAccess = repository.storage().createAccess();
                try {
                    assertThat(GitObjectRead.exists(storageAccess, access1, feature.newId().orElseThrow())).isTrue();
                    return null;
                } finally {
                    storageAccess.discard();
                }
            });
        }
    }

    @Test
    void keepsPersistedPackWhenAtomicRefTransactionIsStale(@TempDir Path directory) throws Exception {
        backend = GitProjectConfiguration.forTests(GitStorage.file(directory, testRuntime.events()), "demo");
        NativeGitRepository repository = createRepository(backend, "demo");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("a").write(new byte[] {0});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initial"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String initial = repository.refs().get("refs/heads/main");
        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, "main", "update",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("a").write(new byte[]{1});
            return null;
        });
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            List<RefUpdateResult> results;
            PackChecksum pack = ingest(repository, update.pack());
            results = context.publish(Optional.of(pack), List.of(RefUpdate.fromWire(
                    "refs/heads/main", TAG_ID, update.refUpdates().getFirst().newId().orElseThrow().toHex())), true);
            assertThat(results).extracting(RefUpdateResult::status).containsExactly(EXPECTED_OLD_MISMATCH);
        } finally {
            backend.close();
        }
        try (GitProjectConfiguration provider =
                GitProjectConfiguration.forTests(GitStorage.file(directory, testRuntime.events()), "demo")) {
            NativeGitRepository reopened = provider.find("demo").valueOrFailure("repository");
            assertThat(reopened.refs()).containsEntry("refs/heads/main", initial);
            reopened.index().withAccess(access2 -> {
                GitStorageAccess storageAccess = reopened.storage().createAccess();
                try {
                    assertThat(GitObjectRead.exists(storageAccess, access2,
                            update.refUpdates().getFirst().newId().orElseThrow())).isTrue();
                    return null;
                } finally {
                    storageAccess.discard();
                }
            });
        }
    }

    @Test
    void retainsRejectionFromTheOpenedRepository() throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        backend.repositories().register("demo", new NativeGitRepository("demo", repository) {
            @Override
            public List<RefUpdateResult> publishReceivedPack(Optional<PackChecksum> received,
                    List<RefUpdate> updates, boolean atomic) {
                publishCalls++;
                List<RefUpdateResult> results = new ArrayList<>();
                for (RefUpdate update : updates) {
                    results.add(new RefUpdateResult(update, EXPECTED_OLD_MISMATCH, Optional.empty()));
                }
                return results;
            }
        });
        FileTestSupport.Prepared update = FileTestSupport.prepared(repository, "main", "update",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("a").write(new byte[]{1});
            return null;
        });
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            List<RefUpdateResult> results;
            PackChecksum pack = ingest(repository, update.pack());
            results = context.publish(Optional.of(pack), update.refUpdates(), true);
            assertThat(publishCalls).isEqualTo(1);
            assertThat(results).extracting(RefUpdateResult::status).containsExactly(EXPECTED_OLD_MISMATCH);
            assertThat(repository.refs()).isEmpty();
        }
    }

    @Test
    void retainsRepositoryOpenedBeforeRefAuthorization() throws Exception {
        NativeGitRepository original = createRepository(backend, "demo");
        replacement = GitProjectConfiguration.forTests(GitStorage.inMemory(testRuntime.events()), "demo");
        NativeGitRepository other = createRepository(replacement, "demo");
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            List<RefUpdateResult> results = context.publish(Optional.empty(),
                    List.of(RefUpdate.fromWire("refs/heads/main", NULL_ID, MAIN_ID)), true);
            assertThat(results).extracting(RefUpdateResult::status).containsExactly(APPLIED);
            assertThat(original.refs()).containsEntry("refs/heads/main", MAIN_ID);
            assertThat(other.refs()).isEmpty();
        }
    }

    @Test
    void deniesUnauthorizedRefWithoutPublishingIt() throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        rejectUpdates = true;
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            List<RefUpdateResult> results = context.publish(Optional.empty(),
                    List.of(RefUpdate.fromWire("refs/heads/feature", NULL_ID, MAIN_ID)), false);
            assertThat(results).extracting(RefUpdateResult::status).containsExactly(ACCESS_DENIED);
            assertThat(repository.refs()).isEmpty();
            assertThat(calls).contains("update demo refs/heads/feature false");
        }
    }

    @Test
    void distinguishesFastForwardAndForcedUpdatesForAuthorization() throws Exception {
        NativeGitRepository repository = backend.create("demo").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("a").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "first"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String first = repository.refs().get("refs/heads/main");
        FileTestSupport.Prepared next = FileTestSupport.prepared(repository, "main", "next",
                VcChangeAuthor.EMPTY, fileAccess -> {
            fileAccess.entry("a").write(new byte[]{2});
            return null;
        });
        try (GitRepositoryContext context = service.open(receiveRequest("demo"), this)) {
            PackChecksum pack = ingest(repository, next.pack());
            assertThat(context.publish(Optional.of(pack), next.refUpdates(), true))
                    .extracting(RefUpdateResult::status).containsExactly(APPLIED);
            assertThat(calls).contains("update demo refs/heads/main false");
            calls.clear();
            assertThat(context.publish(Optional.empty(), List.of(RefUpdate.fromWire("refs/heads/main",
                    next.refUpdates().getFirst().newId().orElseThrow().toHex(), first)), true))
                    .extracting(RefUpdateResult::status).containsExactly(APPLIED);
            assertThat(calls).containsExactly("update demo refs/heads/main true");
        }
    }

    @Test
    void rejectsRefWhoseCommitHasMissingTree() throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        String content = "tree " + "f".repeat(40) + "\nauthor A <a@test> 0 +0000\n"
                + "committer A <a@test> 0 +0000\n\nmissing tree\n";
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT, content.getBytes(StandardCharsets.US_ASCII));
        List<RefUpdateResult> results = service.open(receiveRequest("demo"), this).publish(Optional.empty(),
                List.of(RefUpdate.fromWire("refs/heads/main", NULL_ID, commit.toHex())), true);
        assertThat(results).extracting(RefUpdateResult::status).containsExactly(OBJECT_NOT_FOUND);
        assertThat(repository.refs()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authorizesEachWantAgainstItsReachableBranches(boolean v2) throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, MAIN_ID));
        repository.updateRef(RefUpdate.fromWire("refs/heads/feature", NULL_ID, MAIN_ID));
        repository.updateRef(RefUpdate.fromWire("refs/heads/tag", NULL_ID, TAG_ID));
        FetchRequest request = new FetchRequest();
        request.setMode(v2 ? FetchRequest.Mode.PROTOCOL_V2 : FetchRequest.Mode.SINGLE_ACK);
        request.wants().add(new ObjectId(MAIN_ID));
        request.wants().add(new ObjectId(TAG_ID));
        prepareFetch(service.open(request("demo"), this), request);
        assertThat(calls).containsExactly("read demo", "fetch demo [feature, main]", "fetch demo [tag]");
    }

    @Test
    void authorizesWantedRefAndReportsUnresolvedV2Want() throws Exception {
        NativeGitRepository repository = createRepository(backend, "demo");
        repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, MAIN_ID));
        FetchRequest request = new FetchRequest();
        request.setMode(FetchRequest.Mode.PROTOCOL_V2);
        request.wantRefs().add("HEAD");
        try (GitRepositoryContext context = service.open(request("demo"), this)) {
            prepareFetch(context, request);
            assertThat(calls).contains("fetch demo [main]");
            request.wantRefs().clear();
            request.wants().add(new ObjectId("f".repeat(40)));
            rejectUnresolvedFetch = true;
            assertThatThrownBy(() -> prepareFetch(context, request)).isInstanceOf(AccessDeniedException.class);
            assertThat(calls).contains("fetch demo []");
        }
    }

    @ParameterizedTest
    @CsvSource({"refs/tags/release,false", "HEAD,false", "HEAD,true"})
    void keepsAuthorizedTargetWhenWantedRefMovesDuringAccessCheck(String wantedRef, boolean detached)
            throws Exception {
        NativeGitRepository repository = backend.create("demo").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("a").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "allowed"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        FileTestSupport.initialize(repository, "secret");
        try (GitFileAccess fileAccess = repository.ref("secret").open()) {
            fileAccess.entry("a").write(new byte[] {2});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "denied"));
            repository.ref("secret").update(fileAccess.baseRevision(), commit);
        }

        ObjectId allowed = new ObjectId(repository.refs().get("refs/heads/main"));
        ObjectId denied = new ObjectId(repository.refs().get("refs/heads/secret"));
        if (!wantedRef.equals("HEAD")) {
            assertThat(repository.updateRef(
                    RefUpdate.fromWire(wantedRef, NULL_ID, allowed.toHex())).status()).isEqualTo(APPLIED);
        } else if (detached) {
            repository.index().withAccess(access3 -> {
                access3.updateHead(new Head.Detached(new CommitId(allowed.toBytes())));
                access3.apply();
                return null;
            });
        }
        List<List<String>> checkedBranches = new ArrayList<>();
        GitNativeRepositoryAccessHook hook = new GitNativeRepositoryAccessHook() {
            @Override
            public void beforeFetch(String name, List<String> branches) {
                checkedBranches.add(branches);
                if (!branches.equals(List.of("main"))) {
                    throw new AccessDeniedException("denied branch", null);
                }
                if (wantedRef.equals("HEAD")) {
                    Head next = detached ? new Head.Detached(new CommitId(denied.toBytes()))
                            : new Head.Symbolic(new RefId("refs/heads/secret"));
                    assertThatCode(() -> {
                        repository.index().withAccess(access -> {
                            access.updateHead(next);
                            access.apply();
                            return null;
                        });
                    }).doesNotThrowAnyException();
                } else {
                    assertThat(repository.updateRef(
                            RefUpdate.fromWire(wantedRef, allowed.toHex(), denied.toHex())).status())
                            .isEqualTo(APPLIED);
                }
            }
        };
        try (GitRepositoryContext context = service.open(request("demo"), hook)) {
            GitCapabilities capabilities = new GitCapabilities(List.of(
                    GitCapabilityValue.value(GitCapability.REF_IN_WANT)));
            FetchCommand command = new FetchCommand(context, capabilities);
            FetchRequest request = new FetchRequest();
            request.setMode(FetchRequest.Mode.PROTOCOL_V2);
            request.wantRefs().add(wantedRef);

            FetchNegotiatorIterator iterator = command.prepareNegotiation(request, GitTransport.HTTP);
            iterator.next(NegotiationMessage.Control.DONE);
            FetchPlan plan = command.prepareResponse(iterator.getContext()).orElseThrow();

            assertThat(checkedBranches).containsExactly(List.of("main"));
            assertThat(plan.wantedObjects()).containsExactly(allowed);
            assertThat(plan.wantedRefs()).containsExactly(Map.entry(new RefId(wantedRef), allowed));
            assertThatThrownBy(() -> command.prepareNegotiation(request, GitTransport.HTTP))
                    .isInstanceOf(AccessDeniedException.class).hasMessageContaining("denied branch");
            assertThat(checkedBranches).containsExactly(List.of("main"), List.of("secret"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void authorizesNestedTagByItsTargetAndPreservesAccessDenial(boolean v2) throws Exception {
        NativeGitRepository repository = backend.create("demo").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("a").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initial"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        String target = repository.refs().get("refs/heads/main");
        ObjectId inner = repository.writeObject(GitObjectType.TAG,
                ("object " + target + "\ntype commit\ntag inner\n\nmessage\n")
                        .getBytes(StandardCharsets.US_ASCII));
        ObjectId outer = repository.writeObject(GitObjectType.TAG,
                ("object " + inner + "\ntype tag\ntag nested\n\nmessage\n")
                        .getBytes(StandardCharsets.US_ASCII));
        repository.updateRef(RefUpdate.fromWire("refs/tags/inner", NULL_ID, inner.toHex()));
        repository.updateRef(RefUpdate.fromWire("refs/tags/nested", NULL_ID, outer.toHex()));
        FetchRequest request = new FetchRequest();
        request.setMode(v2 ? FetchRequest.Mode.PROTOCOL_V2 : FetchRequest.Mode.SINGLE_ACK);
        try (GitRepositoryContext context = service.open(request("demo"), this)) {
            for (ObjectId tag : List.of(inner, outer)) {
                request.wants().clear();
                request.wants().add(tag);
                calls.clear();
                prepareFetch(context, request);
                assertThat(calls).containsExactly("fetch demo [main]");
                rejectFetch = true;
                assertThatThrownBy(() -> prepareFetch(context, request)).isInstanceOf(AccessDeniedException.class);
                rejectFetch = false;
            }
            repository.updateRef(RefUpdate.fromWire("refs/heads/main", target, NULL_ID));
            rejectUnresolvedFetch = true;
            calls.clear();
            assertThatThrownBy(() -> prepareFetch(context, request)).isInstanceOf(AccessDeniedException.class);
            assertThat(calls).containsExactly("fetch demo []");
        }
    }

    @Test
    void rejectsUnadvertisedLegacyWant() throws Exception {
        createRepository(backend, "demo");
        try (GitRepositoryContext context = service.open(request("demo"), this)) {
            FetchRequest request = new FetchRequest();
            request.wants().add(new ObjectId(MAIN_ID));
            assertThatThrownBy(() -> prepareFetch(context, request)).isInstanceOf(IOException.class)
                    .hasMessageContaining("not an advertised object");
        }
    }

    @ParameterizedTest
    @CsvSource({"false,main", "true,main", "false,tag", "false,HEAD"})
    void authorizesReachableBlobsAndPreservesAccessDenial(boolean v2, String ref) throws Exception {
        NativeGitRepository repository = backend.create("demo").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "main");
        try (GitFileAccess fileAccess = repository.ref("main").open()) {
            fileAccess.entry("a").write(new byte[] {1});
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(VcChangeAuthor.EMPTY, "initial"));
            repository.ref("main").update(fileAccess.baseRevision(), commit);
        }

        if (!ref.equals("main")) {
            String tip = repository.refs().get("refs/heads/main");
            if (ref.equals("tag")) {
                repository.updateRef(RefUpdate.fromWire("refs/tags/release", NULL_ID, tip));
            } else {
                repository.index().withAccess(access5 -> {
                    access5.updateHead(new Head.Detached(new CommitId(tip)));
                    access5.apply();
                    return null;
                });
            }
            repository.updateRef(RefUpdate.fromWire("refs/heads/main", tip, NULL_ID));
        }
        ObjectId blob = repository.writeObject(GitObjectType.BLOB, new byte[]{1});
        FetchRequest request = new FetchRequest();
        request.setMode(v2 ? FetchRequest.Mode.PROTOCOL_V2 : FetchRequest.Mode.SINGLE_ACK);
        request.wants().add(blob);
        try (GitRepositoryContext context = service.open(request("demo"), this)) {
            String expected = ref.equals("main") ? "fetch demo [main]" : "fetch demo []";
            calls.clear();
            prepareFetch(context, request);
            assertThat(calls).containsExactly(expected);
            rejectFetch = true;
            calls.clear();
            assertThatThrownBy(() -> prepareFetch(context, request)).isInstanceOf(AccessDeniedException.class);
            assertThat(calls).containsExactly(expected);
        }
    }

    private static FetchNegotiatorIterator prepareFetch(GitRepositoryContext context, FetchRequest request)
            throws IOException {
        GitCapabilities capabilities = new GitCapabilities(List.of(
                GitCapabilityValue.value(GitCapability.REF_IN_WANT)));
        return new FetchCommand(context, capabilities).prepareNegotiation(request, GitTransport.HTTP);
    }

    private static PackChecksum ingest(NativeGitRepository repository, byte[] bytes) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
            return repository.ingestAndPublish(input).packChecksum();
        }
    }

    private final class RecordingProvider extends GitProjectConfiguration {
        RecordingProvider() {
            super(GitStorage.inMemory(testRuntime.events()));
        }

        @Override
        public void close() {
            backend.close();
            if (replacement != null) replacement.close();
            super.close();
        }

        @Override
        public boolean isPublicRepositoryName(String name) {
            return publicName;
        }

        @Override
        public boolean exists(String name) {
            lookups++;
            return backend.exists(name);
        }

        @Override
        public Result<NativeGitRepository> find(String name) {
            lookups++;
            return backend.find(name);
        }

        @Override
        public Result<NativeGitRepository> create(String name) {
            return backend.create(name);
        }

    }

    @Override
    public void beforeRead(String name) {
        calls.add("read " + name);
        if (rejectRead) {
            throw new AccessDeniedException("denied read", null);
        }
    }

    @Override
    public void beforeReceive(String name) {
        calls.add("receive " + name);
        if (rejectReceive) {
            throw new AccessDeniedException("denied receive", null);
        }
    }

    @Override
    public void beforeCreate(String name) {
        calls.add("create " + name);
    }

    @Override
    public void beforeWrite(String name) {
        calls.add("write " + name);
    }

    @Override
    public void beforeFetch(String name, List<String> branches) {
        calls.add("fetch " + name + " " + branches);
        if (rejectFetch || rejectUnresolvedFetch && branches.isEmpty()) {
            throw new AccessDeniedException("unresolved want", null);
        }
    }

    @Override
    public void beforeUpdate(String name, String ref, boolean force) {
        calls.add("update " + name + " " + ref + " " + force);
        if (replacement != null) {
            backend = replacement;
        }
        if (rejectUpdates) {
            throw new AccessDeniedException("denied update", null);
        }
    }
}
