package pro.deta.orion.git.parser.v2;

import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.data.RefsSnapshot;
import pro.deta.orion.git.parser.v2.fetch.NegotiationContext;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.GitIndexApi;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.net.io.BufferedByteInputV2;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Repository hooks used by Git commands. Fetch access receives already resolved wants and the same
 * refs snapshot used to resolve them. Checks must not mutate negotiation state or resolve names again;
 * the authorized object IDs remain the targets used to prepare the fetch response.
 * Packfile URI support controls capability advertisement and request validation independently of normal fetch.
 * Ref visibility selects names from the supplied snapshot, including HEAD when visible, without mutating
 * or reloading that snapshot. Commands use the same selection for refs, symrefs, and peeled metadata.
 */
public class GitRepositoryContext implements AutoCloseable {
    private final GitReader reader;
    private final GitStorageApi storageApi;
    private final GitIndexApi indexApi;

    public GitRepositoryContext(GitStorageAccess storage, GitIndexAccess index) {
        this(new GitReader(storage, index));
    }

    protected GitRepositoryContext(GitReader reader) {
        this.reader = reader;
        storageApi = null;
        indexApi = null;
    }

    public GitRepositoryContext(GitStorageApi storage, GitIndexApi index) throws IOException {
        this.storageApi = Objects.requireNonNull(storage, "storage");
        this.indexApi = Objects.requireNonNull(index, "index");
        reader = new GitReader(storage, index);
    }

    public final GitStorageAccess storage() {
        return reader.storage;
    }

    public final GitIndexAccess index() {
        return reader.index;
    }

    @Override
    public void close() throws IOException {
        reader.close();
    }

    public Optional<URI> packUri(PackChecksum id) {
        return Optional.empty();
    }

    public boolean supportsPackfileUris() {
        return true;
    }

    public Set<RefId> visibleRefs(RefsSnapshot snapshot) throws IOException {
        Set<RefId> names = new HashSet<>(snapshot.refs().keySet());
        names.add(new RefId("HEAD"));
        return Set.copyOf(names);
    }

    public void checkFetchAccess(NegotiationContext context, RefsSnapshot snapshot) throws IOException {
    }

    public PackChecksum receivePack(BufferedByteInputV2 input) throws IOException {
        if (indexApi == null) throw new IllegalStateException("Pack ingestion requires a writable repository");
        try (GitPackWriter pack = new GitPackWriter(storageApi, indexApi)) {
            pack.ingest(input);
            return pack.publish().packChecksum();
        }
    }

    public List<RefUpdateResult> publish(Optional<PackChecksum> received, List<RefUpdate> updates, boolean atomic)
            throws IOException {
        if (indexApi == null) {
            throw new IllegalStateException("Ref publication requires an index factory");
        }
        return updateRefs(reader.storage, indexApi, updates, atomic);
    }

    public static List<RefUpdateResult> updateRefs(GitStorageAccess storage, GitIndexApi index,
                                                    List<RefUpdate> updates, boolean atomic) {
        List<RefUpdate> requested = List.copyOf(updates);
        Set<RefId> names = new HashSet<>();
        for (RefUpdate update : requested) {
            update.ref().requireFullName();
            if (!names.add(update.ref())) {
                throw new IllegalArgumentException("Duplicate ref update: " + update.ref());
            }
        }
        try {
            return index.withAccess(reader -> {
                Set<RefId> missing = new HashSet<>();
                for (RefUpdate update : requested) {
                    if (update.newId().isPresent()
                            && !GitObjectRead.exists(storage, reader, update.newId().orElseThrow())) {
                        missing.add(update.ref());
                    }
                }
                if (atomic && missing.isEmpty()) return index.applyRefs(requested);

                List<RefUpdateResult> results = new ArrayList<>(requested.size());
                for (RefUpdate update : requested) {
                    if (missing.contains(update.ref())) {
                        results.add(new RefUpdateResult(update, RefUpdateResult.Status.OBJECT_NOT_FOUND,
                                Optional.empty()));
                    } else if (atomic) {
                        results.add(new RefUpdateResult(update, RefUpdateResult.Status.ATOMIC_ABORTED,
                                Optional.empty()));
                    } else {
                        results.addAll(index.applyRefs(List.of(update)));
                    }
                }
                return List.copyOf(results);
            });
        } catch (IOException error) {
            List<RefUpdateResult> results = new ArrayList<>(requested.size());
            for (RefUpdate update : requested) {
                results.add(new RefUpdateResult(update, RefUpdateResult.Status.STORAGE_ERROR,
                        Optional.ofNullable(error.getMessage())));
            }
            return List.copyOf(results);
        }
    }
}
