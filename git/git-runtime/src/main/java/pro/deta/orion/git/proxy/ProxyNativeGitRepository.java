package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;


import java.io.IOException;
import pro.deta.orion.git.client.GitClientException;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.trace.TraceOperation;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.proxy.GitProxyConfiguration.SyncObservation;
import pro.deta.orion.git.proxy.GitProxyConfiguration.SyncStatus;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/** A remote Git repository backed by a local cache and the native Git client. */
final class ProxyNativeGitRepository extends NativeGitRepository {

    private final GitUrl location;
    private final NativeGitRepository repository;
    private final BootstrapGitTransportFactory transportFactory;
    private volatile AtomicReference<SyncObservation> observation =
            new AtomicReference<>(new SyncObservation(SyncStatus.NOT_CHECKED, null));
    private volatile boolean available = true;

    ProxyNativeGitRepository(
            String name,
            GitUrl location,
            NativeGitRepository repository,
            BootstrapGitTransportFactory transportFactory) {
        super(name, repository);
        this.location = Objects.requireNonNull(location, "location");
        this.repository = Objects.requireNonNull(repository, "repository");
        this.transportFactory = Objects.requireNonNull(transportFactory, "transportFactory");
    }

    ProxyNativeGitRepository named(String name) {
        ProxyNativeGitRepository result = new ProxyNativeGitRepository(
                name, location, repository, transportFactory);
        result.observation = observation;
        return result;
    }

    boolean names(ProxyNativeGitRepository target) {
        return repository == target.repository && transportFactory == target.transportFactory;
    }

    @Override
    protected void revoke() {
        synchronized (repository) {
            available = false;
        }
    }

    private void requireAvailable() {
        if (!available) throw new IllegalStateException("Proxy binding is unavailable");
    }

    SyncObservation syncObservation() {
        return observation.get();
    }

    Credentials credentials() {
        return transportFactory.credentials();
    }

    GitUrl location() {
        return location;
    }

    String repositoryName() {
        return repository.name();
    }

    private void observed(SyncStatus status) {
        observation.set(new SyncObservation(status, Instant.now()));
    }

    @Override
    @TraceOperation
    public void refresh() {
        synchronized (repository) {
            requireAvailable();
            try {
                transportFactory.withTransport(location, (selected, transport) -> {
                    fetch(selected, transportFactory.peer(selected, transport), repository);
                    return null;
                });
                observed(SyncStatus.SUCCESS);
            } catch (BootstrapGitProxyException error) {
                observed(error.status());
                throw error;
            } catch (Exception error) {
                observed(SyncStatus.UNAVAILABLE);
                throw new BootstrapGitProxyException("upstream synchronization", error);
            }
        }
    }

    static void fetch(GitUrl location, GitRepository peer, NativeGitRepository repository) {
        RefId ref = new RefId(location.refName());
        try {
            if (repository.fetch(peer, ref, ref).isEmpty() && repository.refs().containsKey(ref.value())) {
                throw new BootstrapGitProxyException("required ref lookup");
            }
        } catch (GitClientException failure) {
            throw new BootstrapGitProxyException("upstream discovery", failure.failure());
        } catch (GitRefConflictException conflict) {
            throw new BootstrapGitProxyException("local ref publication", SyncStatus.CONFLICT, conflict);
        } catch (IncompleteFetchException failure) {
            throw new BootstrapGitProxyException("complete object validation", failure);
        } catch (IOException failure) {
            throw new BootstrapGitProxyException("upstream synchronization", failure);
        }
    }

    @Override
    @TraceOperation
    public List<RefUpdateResult> publishReceivedPack(
            Optional<PackChecksum> received,
            @TraceOperation List<RefUpdate> updates,
            @TraceOperation boolean atomic) {
        synchronized (repository) {
            requireAvailable();
            try {
                List<RefUpdateResult> results = publishUpdates(received, updates, atomic);
                observed(status(results));
                return results;
            } catch (BootstrapGitProxyException error) {
                observed(error.status());
                throw error;
            } catch (RuntimeException error) {
                observed(SyncStatus.UNAVAILABLE);
                throw error;
            }
        }
    }

    @Override
    public List<RefUpdateResult> updateRefs(List<RefUpdate> updates, boolean atomic) {
        return publishReceivedPack(Optional.empty(), updates, atomic);
    }

    @Override
    public NativeGitRepository eventSource() {
        return repository;
    }

    @Override
    public ObjectId writeObject(GitObjectType type, byte[] data) {
        throw new UnsupportedOperationException("Proxy objects require a ref publication");
    }

    @Override
    public void close() {
        revoke();
    }

    @Override
    protected NativeGitRepository backing() {
        requireAvailable();
        return repository;
    }

    private List<RefUpdateResult> publishUpdates(
            Optional<PackChecksum> received,
            List<RefUpdate> updates,
            boolean atomic) {
        Objects.requireNonNull(received, "received");
        Objects.requireNonNull(updates, "updates");
        refresh();
        List<RefUpdateResult> preview = repository.previewRefUpdates(updates, atomic);
        List<RefUpdate> candidates = applied(preview);
        if (candidates.isEmpty()) return preview;
        for (RefUpdate update : candidates) validateClosure(update);
        PushResult push;
        try {
            push = transportFactory.withTransport(location, (selected, transport) -> {
                try {
                    return repository.push(transportFactory.peer(selected, transport), received, candidates, atomic);
                } catch (GitClientException failure) {
                    throw new BootstrapGitProxyException("upstream ref publication", failure.failure());
                }
            });
        } catch (BootstrapGitProxyException error) {
            throw error;
        } catch (Exception error) {
            throw new BootstrapGitProxyException("upstream ref publication", error);
        }
        if (push.refs().size() != candidates.size()) {
            throw new BootstrapGitProxyException("upstream ref publication");
        }
        List<RefUpdate> accepted = applied(push.refs());
        if (atomic && accepted.size() != candidates.size()) {
            return merge(preview, abort(push.refs()));
        }
        List<RefUpdateResult> local = accepted.isEmpty() ? List.of() : repository.updateRefs(accepted, atomic);
        return merge(preview, merge(push.refs(), local));
    }

    private static List<RefUpdate> applied(List<RefUpdateResult> results) {
        List<RefUpdate> updates = new ArrayList<>();
        for (RefUpdateResult result : results) {
            if (result.status() == RefUpdateResult.Status.APPLIED) updates.add(result.update());
        }
        return updates;
    }

    private static List<RefUpdateResult> merge(List<RefUpdateResult> results, List<RefUpdateResult> applied) {
        List<RefUpdateResult> merged = new ArrayList<>(results.size());
        int index = 0;
        for (RefUpdateResult result : results) {
            merged.add(result.status() == RefUpdateResult.Status.APPLIED ? applied.get(index++) : result);
        }
        return List.copyOf(merged);
    }

    private static List<RefUpdateResult> abort(List<RefUpdateResult> results) {
        List<RefUpdateResult> aborted = new ArrayList<>();
        for (RefUpdateResult result : results) {
            aborted.add(result.status() == RefUpdateResult.Status.APPLIED
                    ? new RefUpdateResult(result.update(), RefUpdateResult.Status.ATOMIC_ABORTED, Optional.empty())
                    : result);
        }
        return aborted;
    }

    private void validateClosure(
            RefUpdate update) {
        if (update.newId().isEmpty()) {
            return;
        }
        try {
            if (!repository.hasCompleteObjectClosure(update.newId().orElseThrow())) {
                throw new BootstrapGitProxyException("complete object validation");
            }
        } catch (BootstrapGitProxyException error) {
            throw error;
        } catch (RuntimeException error) {
            throw new BootstrapGitProxyException("complete object validation");
        }
    }

    private static SyncStatus status(List<RefUpdateResult> results) {
        SyncStatus status = SyncStatus.SUCCESS;
        for (RefUpdateResult result : results) {
            if (result.status() == RefUpdateResult.Status.EXPECTED_OLD_MISMATCH) return SyncStatus.CONFLICT;
            if (result.status() != RefUpdateResult.Status.APPLIED) status = SyncStatus.UNAVAILABLE;
        }
        return status;
    }
}
