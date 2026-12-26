package pro.deta.orion.git.parser.v2.index;

import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.data.Head;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.data.RefsSnapshot;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.util.VcRevision;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Opens independent accesses with a fixed set of writable refs and their original values.
 * Names capture current values without preparing changes; complete updates validate expected values
 * and prepare their targets immediately. An access without refs may modify HEAD; only an access
 * created for a pack may add objects or publish that pack's index.
 * Closing the owner prevents new accesses; existing accesses may still apply or discard.
 * Active accesses are exposed as a read-only snapshot for maintenance observation, not as a deletion lock.
 */
public interface GitIndexApi extends AutoCloseable {
    @Override
    void close() throws IOException;

    default GitIndexAccess createAccess() throws IOException {
        return createAccess(Set.of());
    }

    default GitIndexAccess createAccess(Optional<PackId> packId) throws IOException {
        return createAccess(Set.of(), packId);
    }

    GitIndexAccess createAccess(Set<RefId> refs) throws IOException;

    GitIndexAccess createAccess(Set<RefId> refs, Optional<PackId> packId) throws IOException;

    GitIndexAccess createAccess(List<RefUpdate> updates) throws IOException;

    GitIndexAccess createAccess(List<RefUpdate> updates, Optional<PackId> packId) throws IOException;

    GitHashAlgorithm hashAlgorithm();

    default VcRevision resolve(VcRevision.Latest latest) throws IOException {
        return withAccess(access -> {
            RefsSnapshot snapshot = access.snapshotRefs(new RefSelection.All());
            ObjectId current = snapshot.head() instanceof Head.Detached detached
                    ? detached.target() : snapshot.refs().get(((Head.Symbolic) snapshot.head()).target());
            return current == null ? new VcRevision.Absent() : new VcRevision.Stored(current.toHex());
        });
    }

    /** Reads the current symbolic or detached HEAD from the index. */
    default Head getHEAD() throws IOException {
        return withAccess(access -> access.snapshotRefs(new RefSelection.Head()).head());
    }

    default void setHead(Head head) throws IOException {
        withAccess(access -> {
            access.updateHead(head);
            access.apply();
            return null;
        });
    }

    /** Publish one atomic group, checking every expected target. */
    default List<RefUpdateResult> applyRefs(List<RefUpdate> updates) {
        List<RefUpdate> requested = List.copyOf(updates);
        if (requested.isEmpty()) return List.of();
        Optional<String> message = Optional.empty();
        RefUpdateResult.Status status = RefUpdateResult.Status.APPLIED;
        RefId conflict = null;
        try {
            withAccess(requested, access -> {
                access.apply();
                return null;
            });
        } catch (GitRefConflictException failure) {
            conflict = failure.update().ref();
            status = RefUpdateResult.Status.ATOMIC_ABORTED;
            message = Optional.of(failure.getMessage());
        } catch (IOException failure) {
            status = RefUpdateResult.Status.STORAGE_ERROR;
            message = Optional.ofNullable(failure.getMessage());
        }
        List<RefUpdateResult> results = new ArrayList<>(requested.size());
        for (RefUpdate update : requested) {
            results.add(new RefUpdateResult(update, update.ref().equals(conflict)
                    ? RefUpdateResult.Status.EXPECTED_OLD_MISMATCH : status, message));
        }
        return List.copyOf(results);
    }

    Set<GitIndexAccess> activeAccesses();

    default <T, E extends Exception> T withAccess(Operation<T, E> operation) throws IOException, E {
        return withAccess(Set.of(), operation);
    }

    default <T, E extends Exception> T withAccess(Optional<PackId> packId, Operation<T, E> operation)
            throws IOException, E {
        return run(createAccess(packId), operation);
    }

    default <T, E extends Exception> T withAccess(Set<RefId> refs, Operation<T, E> operation)
            throws IOException, E {
        return run(createAccess(refs), operation);
    }

    default <T, E extends Exception> T withAccess(Set<RefId> refs, Optional<PackId> packId,
                                                  Operation<T, E> operation)
            throws IOException, E {
        return run(createAccess(refs, packId), operation);
    }

    default <T, E extends Exception> T withAccess(List<RefUpdate> updates, Operation<T, E> operation)
            throws IOException, E {
        return run(createAccess(updates), operation);
    }

    default <T, E extends Exception> T withAccess(List<RefUpdate> updates, Optional<PackId> packId,
                                                  Operation<T, E> operation) throws IOException, E {
        return run(createAccess(updates, packId), operation);
    }

    private static <T, E extends Exception> T run(GitIndexAccess access, Operation<T, E> operation)
            throws IOException, E {
        Throwable primary = null;
        try {
            return operation.run(access);
        } catch (Exception | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            try {
                access.discard();
            } catch (IOException | RuntimeException | Error cleanup) {
                if (primary == null) throw cleanup;
                primary.addSuppressed(cleanup);
            }
        }
    }

    @FunctionalInterface
    interface Operation<T, E extends Exception> {
        T run(GitIndexAccess access) throws IOException, E;
    }
}
