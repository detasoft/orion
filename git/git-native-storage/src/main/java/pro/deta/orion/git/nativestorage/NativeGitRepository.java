package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.fileapi.GitFileApi;
import pro.deta.orion.git.local.LocalGitIndex;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.nativestorage.receive.NativeGitReceivePack;
import pro.deta.orion.git.parser.v2.GitPackWriter;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.GitRepositoryContext;
import pro.deta.orion.git.parser.v2.capability.GitCapabilities;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.fetch.FetchPlan;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.GitIndexApi;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.index.RefSelection;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.object.LooseObject;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.git.parser.v2.storage.local.LocalGitStorage;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.trace.TraceOperation;
import pro.deta.orion.util.VcRevision;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Function;

/**
 * Native Git objects and ref publication. File operations use the selected revision.
 * Ref changes are dispatched asynchronously while the event manager is running. Bootstrap changes are
 * observed through the initial configuration load before runtime event processing starts.
 */
public class NativeGitRepository implements GitRepository, GitFileApi, AutoCloseable {
    private final RepositoryId id;
    private final GitStorageApi storage;
    private final GitIndexApi index;
    private final OrionEventManager events;

    public NativeGitRepository(String name, GitStorageApi storage, GitIndexApi index, OrionEventManager events) {
        id = new RepositoryId(name, UUID.randomUUID());
        this.storage = Objects.requireNonNull(storage, "storage");
        this.index = Objects.requireNonNull(index, "index");
        this.events = Objects.requireNonNull(events, "events");
    }

    public static NativeGitRepository createInMemory(RepositoryName name, OrionEventManager events) {
        return new NativeGitRepository(name.value(), new InMemoryStorage(),
                new InMemoryIndex(new RefId("refs/heads/main")), events);
    }

    public static NativeGitRepository openLocal(RepositoryName name, Path directory, String initialHead,
            OrionEventManager events) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(initialHead, "initialHead");
        try {
            GitStorageApi storage = new LocalGitStorage(directory);
            return new NativeGitRepository(name.value(), storage,
                    new LocalGitIndex(directory, new RefId(initialHead)), events);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot open repository " + name.value(), failure);
        }
    }

    protected NativeGitRepository(String name, NativeGitRepository backing) {
        this(name, backing.storage, backing.index, backing.events);
    }

    protected NativeGitRepository backing() {
        return this;
    }

    @TestOnly
    public GitStorageApi storage() {
        return backing().storage;
    }

    @TestOnly
    public GitIndexApi index() {
        return backing().index;
    }

    /** Read-only cleanup candidates; a later deletion must recheck concurrent access. */
    public Set<PackId> packCleanupCandidates() throws IOException {
        NativeGitRepository source = backing();
        return source.index.withAccess(access -> source.storage.withAccess(bytes -> {
            Set<PackId> candidates = new HashSet<>(bytes.packIds());
            for (GitIndexAccess active : source.index.activeAccesses()) {
                active.packId().ifPresent(candidates::remove);
            }
            for (PackMetadata pack : access.packs()) {
                candidates.remove(pack.packId());
            }
            return Set.copyOf(candidates);
        }));
    }

    public boolean supportsLocalPackCleanup() {
        return backing().storage instanceof LocalGitStorage;
    }

    /** Local-only cleanup. An empty result means another index access was active and the run was skipped. */
    public OptionalInt deleteExpiredLocalPacks(Instant cutoff) throws IOException {
        Objects.requireNonNull(cutoff, "cutoff");
        NativeGitRepository source = backing();
        if (!(source.storage instanceof LocalGitStorage local)
                || !(source.index instanceof LocalGitIndex localIndex)) {
            return OptionalInt.of(0);
        }
        Optional<Integer> deleted = localIndex.whenIdle(access -> local.withAccess(bytes -> {
            Set<PackId> candidates = new HashSet<>(bytes.packIds());
            for (PackMetadata published : access.packs()) {
                candidates.remove(published.packId());
            }
            int count = 0;
            for (PackId id : candidates) {
                if (local.deleteExpiredPack(id, cutoff)) count++;
            }
            return count;
        }));
        return deleted.isPresent() ? OptionalInt.of(deleted.get()) : OptionalInt.empty();
    }

    public GitHashAlgorithm hashAlgorithm() {
        return backing().index.hashAlgorithm();
    }

    public String name() {
        return id.name();
    }

    public RepositoryId repositoryId() {
        return eventSource().id;
    }

    @Override
    public GitFileAccess openFiles(VcRevision.ReadTarget target) {
        return GitFileAccess.open(this, target);
    }

    public void refresh() {
    }

    public GitRef ref(String name) {
        return new GitRef(this, name);
    }

    public Map<String, String> refs() {
        try {
            return backing().index.withAccess(access -> {
                Map<String, String> refs = new LinkedHashMap<>();
                for (Map.Entry<RefId, ObjectId> ref : access.snapshotRefs(new RefSelection.All()).refs().entrySet()) {
                    refs.put(ref.getKey().value(), ref.getValue().toHex());
                }
                return Map.copyOf(refs);
            });
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public void fetch(Fetch selection) throws IOException {
        refresh();
        Map<String, String> advertised = refs();
        Set<ObjectId> wants = new LinkedHashSet<>(selection.wants(advertised));
        if (wants.isEmpty()) return;
        for (ObjectId want : wants) {
            if (!advertised.containsValue(want.toHex())) throw new IOException("Unadvertised object requested");
        }
        Set<ObjectId> haves = new LinkedHashSet<>(selection.haves());
        transfer(out -> writePack(wants, haves, Optional.empty(), out), selection::ingest);
    }

    public Map<String, String> fetch(GitRepository peer, RefId source, RefId target) throws IOException {
        return fetch(peer, name -> source.value().equals(name) ? target.value() : null);
    }

    public record BranchTips(Optional<ObjectId> local, Optional<ObjectId> upstream) {}

    /**
     * Creates or fast-forwards a native branch. Returns the upstream tip observed during fetch.
     * An unchanged branch is not written or rechecked for concurrent movement.
     */
    public CommitId pull(GitRepository peer, RefId source, RefId target) throws IOException {
        BranchTips tips = fetchBranch(peer, source, target);
        ObjectId upstream = tips.upstream().orElseThrow(
                () -> new GitOperationException("Missing upstream branch " + source));
        CommitId tip = new CommitId(upstream.toHex());
        if (tips.local().equals(tips.upstream())) return tip;
        if (tips.local().isPresent()) {
            try (GitReader reader = openReader()) {
                if (!reader.graph().isAncestor(tips.local().orElseThrow(), tip)) {
                    throw new GitOperationException("Cannot fast-forward " + target);
                }
            }
        }
        requireSuccess(updateRefs(List.of(new RefUpdate(target, tips.local(), tips.upstream())), true));
        return tip;
    }

    /** Fetches one branch's objects without publishing refs. The local tip predates the exchange. */
    public BranchTips fetchBranch(GitRepository peer, RefId source, RefId target) throws IOException {
        if (backing() != this) throw new UnsupportedOperationException("Cannot pull into a Git proxy");
        source.requireFullName();
        target.requireFullName();
        if (!source.value().startsWith("refs/heads/") || !target.value().startsWith("refs/heads/")) {
            throw new IllegalArgumentException("Pull requires branch refs");
        }
        Map<String, String> before = refs();
        String selected = receive(peer, name -> source.value().equals(name) ? target.value() : null,
                before, false).get(source.value());
        Optional<ObjectId> local = Optional.ofNullable(before.get(target.value())).map(ObjectId::new);
        Optional<ObjectId> upstream = Optional.ofNullable(selected).map(ObjectId::new);
        Optional<ObjectId> tip = upstream.or(() -> local);
        if (tip.isPresent()) {
            List<IndexedObject> locations = index.withAccess(access -> access.locations(tip.orElseThrow()));
            if (locations.isEmpty() || locations.getFirst().type() != GitObjectType.COMMIT) {
                throw new GitOperationException("Branch does not point to a commit: "
                        + (upstream.isPresent() ? source : target));
            }
        }
        return new BranchTips(local, upstream);
    }

    public Map<String, String> fetch(GitRepository peer, Function<String, String> target) throws IOException {
        return receive(peer, target, refs(), true);
    }

    private Map<String, String> receive(GitRepository peer, Function<String, String> target,
            Map<String, String> before, boolean publishRefs) throws IOException {
        List<RefUpdate> updates = new ArrayList<>();
        Map<String, String> selected = new LinkedHashMap<>();
        Set<ObjectId> wants = new LinkedHashSet<>();
        try (GitPackWriter pack = newPack()) {
            peer.fetch(new Fetch() {
                @Override
                public List<ObjectId> wants(Map<String, String> advertised) throws IOException {
                    for (Map.Entry<String, String> entry : advertised.entrySet()) {
                        String local = target.apply(entry.getKey());
                        if (local == null) continue;
                        selected.put(entry.getKey(), entry.getValue());
                        String old = before.get(local);
                        if (entry.getValue().equals(old)) continue;
                        ObjectId tip = new ObjectId(entry.getValue());
                        if (publishRefs) {
                            updates.add(new RefUpdate(new RefId(local), Optional.ofNullable(old).map(ObjectId::new),
                                    Optional.of(tip)));
                        }
                        if (!complete(tip)) wants.add(tip);
                    }
                    return List.copyOf(wants);
                }

                @Override
                public List<ObjectId> haves() {
                    Set<ObjectId> ids = new LinkedHashSet<>();
                    for (String id : before.values()) ids.add(new ObjectId(id));
                    return List.copyOf(ids);
                }

                @Override
                public void ingest(BufferedByteInputV2 input) throws IOException {
                    pack.ingest(input);
                }
            });
            if (!wants.isEmpty()) pack.publish();
        }
        for (ObjectId tip : wants) {
            if (!complete(tip)) throw new IncompleteFetchException(null);
        }
        if (!updates.isEmpty()) requireSuccess(updateRefs(updates, true));
        return Map.copyOf(selected);
    }

    private boolean complete(ObjectId tip) throws IncompleteFetchException {
        try {
            return hasCompleteObjectClosure(tip);
        } catch (UncheckedIOException failure) {
            throw new IncompleteFetchException(failure.getCause());
        }
    }

    public static final class IncompleteFetchException extends IOException {
        private IncompleteFetchException(IOException cause) {
            super("Incomplete fetched object graph", cause);
        }
    }

    public PushResult push(GitRepository peer, List<RefUpdate> updates, boolean atomic) throws IOException {
        return push(peer, Optional.empty(), updates, atomic);
    }

    public PushResult push(GitRepository peer, Optional<PackChecksum> received,
            List<RefUpdate> updates, boolean atomic) throws IOException {
        return push(peer, received, ignored -> updates, atomic);
    }

    public PushResult push(GitRepository peer, UpdateSelection selection, boolean atomic) throws IOException {
        return push(peer, Optional.empty(), selection, atomic);
    }

    private PushResult push(GitRepository peer, Optional<PackChecksum> received,
            UpdateSelection selection, boolean atomic) throws IOException {
        Set<ObjectId> wants = new LinkedHashSet<>();
        Set<ObjectId> haves = new LinkedHashSet<>();
        return peer.push(advertised -> {
            List<RefUpdate> updates = selection.select(advertised);
            for (RefUpdate update : updates) {
                update.newId().ifPresent(wants::add);
                update.expectedOld().ifPresent(haves::add);
            }
            return updates;
        }, atomic, output -> {
            if (!wants.isEmpty()) writePack(wants, haves, received, output);
        });
    }

    @Override
    public PushResult push(UpdateSelection selection, boolean atomic, PackSource source) throws IOException {
        refresh();
        Map<String, String> advertised = refs();
        List<RefUpdate> updates = List.copyOf(selection.select(advertised));
        if (updates.isEmpty()) return new PushResult(advertised, "ok", List.of());
        Optional<PushResult> early = PushResult.preflight(advertised, updates);
        if (early.isPresent()) return early.get();
        Optional<PackChecksum> received = Optional.empty();
        for (RefUpdate update : updates) {
            if (update.newId().isEmpty()) continue;
            try (GitPackWriter pack = newPack()) {
                transfer(source, pack::ingest);
                received = Optional.of(pack.publish().packChecksum());
            }
            break;
        }
        Optional<PackChecksum> checksum = received;
        List<RefUpdateResult> results = NativeGitReceivePack.complete(name(), this, updates, atomic,
                GitNativeRepositoryAccessHook.ALLOW_ALL, valid -> publishReceivedPack(checksum, valid, atomic));
        return new PushResult(advertised, "ok", results);
    }

    private void writePack(Set<ObjectId> wants, Set<ObjectId> haves, Optional<PackChecksum> received,
            BufferedByteOutput output) throws IOException {
        try (GitReader reader = openReader()) {
            Set<ObjectId> local = new LinkedHashSet<>();
            for (ObjectId have : haves) {
                if (reader.read(have, (type, size, base, source) -> true).isPresent()) local.add(have);
            }
            haves = local;
            if (received.isPresent()) {
                Set<ObjectId> required = reader.graph().reachableObjects(wants, false);
                required.removeAll(reader.graph().reachableObjects(haves, true));
                for (PackMetadata pack : reader.packs(received.get())) {
                    if (reader.objectIds(pack).containsAll(required)) {
                        reader.writePack(pack, output);
                        output.flush();
                        return;
                    }
                }
            }
            FetchPlan plan = new FetchPlan(wants, Map.of(), haves, Set.of(), OptionalInt.empty(),
                    OptionalLong.empty(), Set.of(), Optional.empty(), new GitCapabilities(), Set.of());
            reader.writePack(plan, output);
            output.flush();
        }
    }

    @FunctionalInterface
    private interface PackSink {
        void ingest(BufferedByteInputV2 input) throws IOException;
    }

    private static void transfer(PackSource source, PackSink sink) throws IOException {
        PipedInputStream pipe = new PipedInputStream(65536);
        PipedOutputStream output = new PipedOutputStream(pipe);
        FutureTask<Void> send = new FutureTask<>(() -> {
            try (output) {
                source.write(new OutputStreamBufferedByteOutput(output));
            }
            return null;
        });
        Thread.startVirtualThread(send);
        try (BufferedByteInputV2 input = new BufferedByteInputV2(pipe)) {
            try {
                sink.ingest(input);
            } catch (java.io.EOFException truncated) {
                // A failed producer also closes the pipe. Report its cause when available.
                pipe.close();
                send.get();
                throw truncated;
            }
            if (input.buffer() != null) throw new IOException("Unexpected bytes after pack");
            send.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        } catch (ExecutionException failure) {
            throw new IOException("Cannot send pack", failure.getCause());
        } finally {
            send.cancel(true);
        }
    }

    public void requireSuccess(List<RefUpdateResult> results) throws IOException {
        for (RefUpdateResult result : results) {
            if (result.status() == RefUpdateResult.Status.EXPECTED_OLD_MISMATCH) {
                RefUpdate update = result.update();
                Optional<ObjectId> actual;
                try {
                    actual = findRef(update.ref());
                } catch (IOException | RuntimeException failure) {
                    throw new GitRefConflictException(update, failure);
                }
                throw new GitRefConflictException(update, actual);
            }
        }
        for (RefUpdateResult result : results) {
            if (result.status() != RefUpdateResult.Status.APPLIED) {
                throw new GitOperationException("Cannot update Git ref " + result.update().ref() + ": "
                        + result.message().orElse(result.status().name()));
            }
        }
    }

    public RefUpdateResult updateRef(RefUpdate update) {
        return updateRefs(List.of(update), true).getFirst();
    }

    private record BranchKey(RepositoryId repository, RefId ref) {}

    public NativeGitRepository eventSource() {
        return this;
    }

    public OrionEventManager events() {
        return events;
    }

    public GitReader openReader() throws IOException {
        NativeGitRepository source = backing();
        return new GitReader(source.storage, source.index);
    }

    public GitPackWriter newPack() throws IOException {
        NativeGitRepository source = backing();
        return new GitPackWriter(source.storage, source.index);
    }

    Optional<ObjectId> findRef(RefId ref) throws IOException {
        return backing().index.withAccess(access -> access.findRef(ref));
    }

    public Head head() throws IOException {
        return backing().index.getHEAD();
    }

    public void setHead(Head head) throws IOException {
        backing().index.setHead(head);
    }

    public VcRevision resolve(VcRevision.Latest latest) throws IOException {
        return backing().index.resolve(latest);
    }

    public ObjectId writeObject(GitObjectType type, byte[] data) {
        try (GitPackWriter pack = newPack()) {
            ObjectId id = pack.add(type, data);
            pack.publish();
            return id;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public Optional<LooseObject> readObject(ObjectId id) {
        try (GitReader reader = openReader()) {
            return reader.read(id, (type, size, base, input) ->
                    new LooseObject(id, type, input.readBytes(Math.toIntExact(size))));
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public PackMetadata ingestAndPublish(BufferedByteInputV2 input) throws IOException {
        try (GitPackWriter pack = newPack()) {
            pack.ingest(input);
            return pack.publish();
        }
    }

    public List<RefUpdateResult> publishPack(byte[] bytes, List<RefUpdate> updates, boolean atomic,
                                            GitNativeRepositoryAccessHook accessHook) throws GitOperationException {
        accessHook.beforeReceive(name());
        accessHook.beforeWrite(name());
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
            PackChecksum id = ingestAndPublish(input).packChecksum();
            return NativeGitReceivePack.complete(name(), this, updates, atomic, accessHook,
                    valid -> publishReceivedPack(Optional.of(id), valid, atomic));
        } catch (IOException failure) {
            throw new GitOperationException("Cannot publish file update pack", failure);
        }
    }

    public List<RefUpdateResult> publishReceivedPack(Optional<PackChecksum> pack, List<RefUpdate> updates, boolean atomic) {
        return updateRefs(updates, atomic);
    }

    @TraceOperation("*")
    public List<RefUpdateResult> updateRefs(List<RefUpdate> updates, boolean atomic) {
        List<RefUpdate> requested = List.copyOf(updates);
        List<BranchKey> keys = new ArrayList<>(requested.size());
        for (RefUpdate update : requested) keys.add(new BranchKey(repositoryId(), update.ref()));
        return events.execute(keys, () -> applyAndPublish(requested, atomic));
    }

    private List<RefUpdateResult> applyAndPublish(List<RefUpdate> updates, boolean atomic) {
        List<RefUpdateResult> results;
        try {
            results = backing().storage.withAccess(bytes ->
                    GitRepositoryContext.updateRefs(bytes, index, updates, atomic));
        } catch (IOException failure) {
            List<RefUpdateResult> failed = new ArrayList<>();
            for (RefUpdate update : updates) {
                failed.add(new RefUpdateResult(update, RefUpdateResult.Status.STORAGE_ERROR,
                        Optional.ofNullable(failure.getMessage())));
            }
            return List.copyOf(failed);
        }
        for (RefUpdateResult result : results) {
            if (result.status() != RefUpdateResult.Status.APPLIED
                    || result.update().expectedOld().equals(result.update().newId())) {
                continue;
            }
            if (events.isRunning()) {
                RepositoryRefChanged event = new RepositoryRefChanged(repositoryId(), result.update());
                events.publish(new BranchKey(event.repositoryId(), event.ref()), event);
            }
        }
        return results;
    }

    public List<RefUpdateResult> previewRefUpdates(List<RefUpdate> updates, boolean atomic) {
        Map<String, String> refs = refs();
        List<RefUpdateResult> results = new ArrayList<>(updates.size());
        boolean failed = false;
        for (RefUpdate update : updates) {
            RefUpdateResult.Status status = Objects.equals(refs.get(update.ref().value()),
                    update.expectedOld().map(ObjectId::toHex).orElse(null))
                    ? RefUpdateResult.Status.APPLIED : RefUpdateResult.Status.EXPECTED_OLD_MISMATCH;
            failed |= status != RefUpdateResult.Status.APPLIED;
            results.add(new RefUpdateResult(update, status, Optional.empty()));
        }
        if (atomic && failed) {
            for (int index = 0; index < results.size(); index++) {
                if (results.get(index).status() == RefUpdateResult.Status.APPLIED) {
                    results.set(index, new RefUpdateResult(updates.get(index),
                            RefUpdateResult.Status.ATOMIC_ABORTED, Optional.empty()));
                }
            }
        }
        return List.copyOf(results);
    }

    public boolean hasCompleteObjectClosure(ObjectId root) {
        try (GitReader reader = openReader()) {
            return reader.graph().hasCompleteClosure(root);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    protected void revoke() {
    }

    @Override
    public void close() {
        try (storage; index) {
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

}
