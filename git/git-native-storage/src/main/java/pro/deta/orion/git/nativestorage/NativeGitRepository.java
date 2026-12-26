package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.fileapi.GitFileApi;
import pro.deta.orion.git.local.LocalGitIndex;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;
import pro.deta.orion.git.nativestorage.receive.NativeGitReceivePack;
import pro.deta.orion.git.parser.v2.GitPackWriter;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.parser.v2.GitRepositoryContext;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.GitIndexApi;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.index.RefSelection;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.object.LooseObject;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.git.parser.v2.storage.local.LocalGitStorage;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.trace.TraceOperation;
import pro.deta.orion.util.VcRevision;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;

/**
 * Native Git objects and ref publication. File operations use the selected revision.
 * Ref changes are dispatched asynchronously while the event manager is running. Bootstrap changes are
 * observed through the initial configuration load before runtime event processing starts.
 */
public class NativeGitRepository implements GitFileApi, AutoCloseable {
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

    public GitStorageApi storage() {
        return backing().storage;
    }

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

    public PackMetadata publishPack(PackMetadata pack) throws IOException {
        return index.withAccess(Optional.of(pack.packId()), access -> {
            storage.withAccess(bytes -> {
                if (!bytes.exists(pack.packId())) {
                    throw new IOException("Cannot publish missing pack: " + pack.packId());
                }
                return null;
            });
            return access.publishIndex(pack);
        });
    }

    public void writePack(PackMetadata pack, BufferedByteOutput output) throws IOException {
        try (GitReader reader = openReader()) {
            reader.writePack(pack, output);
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

    @Override
    public void close() {
        try (storage; index) {
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

}
