package pro.deta.orion.git.nativestorage;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/** Owns registered repositories and opens storage-backed repositories on demand. */
public class GitRepositories implements AutoCloseable {
    private final ConcurrentMap<RepositoryName, NativeGitRepository> repositoriesByName =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<RepositoryKey, NativeGitRepository> opened = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile Map<RepositoryName, GitStorage> storageByName = Map.of();
    private boolean bootstrapFixed;
    private boolean closed;

    public void replaceStorageBindings(Map<String, GitStorage> bindings) {
        Map<RepositoryName, GitStorage> next = new HashMap<>();
        for (Map.Entry<String, GitStorage> binding : bindings.entrySet()) {
            RepositoryName name = RepositoryName.parse(binding.getKey());
            if (!name.value().equals(binding.getKey()) || name.isReserved()) {
                throw new IllegalArgumentException("Invalid repository name: " + binding.getKey());
            }
            next.put(name, binding.getValue());
        }
        operation(() -> storageByName = Map.copyOf(next));
    }

    public void register(String name, NativeGitRepository repository) {
        operation(() -> repositoriesByName.put(RepositoryName.parse(name), repository));
    }

    public void unregister(String name) {
        operation(() -> repositoriesByName.remove(RepositoryName.parse(name)));
    }

    public List<String> registeredNames() {
        return operation(() -> {
            TreeSet<String> names = new TreeSet<>();
            for (RepositoryName name : storageByName.keySet()) names.add(name.value());
            for (RepositoryName name : repositoriesByName.keySet()) {
                if (!name.isReserved()) names.add(name.value());
            }
            return List.copyOf(names);
        });
    }

    public boolean isPublicRepositoryName(String repositoryName) {
        RepositoryName name = RepositoryName.parse(repositoryName);
        if (name.value().equals("bootstrap") || name.value().startsWith("bootstrap/proxy-")) return false;
        return !name.isReserved() || repositoriesByName.containsKey(name);
    }

    public <T> T duringBootstrap(Supplier<T> action) {
        synchronized (repositoriesByName) {
            if (bootstrapFixed) throw new IllegalStateException("Bootstrap sources are fixed after activation");
            return operation(action);
        }
    }

    public void finishBootstrap() {
        synchronized (repositoriesByName) {
            bootstrapFixed = true;
        }
    }

    public Optional<NativeGitRepository> bootstrapRepository(String alias) {
        if (!RepositoryName.isBootstrap(alias)) throw new IllegalArgumentException("Invalid bootstrap alias");
        return operation(() -> Optional.ofNullable(repositoriesByName.get(RepositoryName.parse(alias))));
    }

    public boolean isRegistered(String repositoryName) {
        RepositoryName name = RepositoryName.parse(repositoryName);
        return repositoriesByName.containsKey(name) || storageByName.containsKey(name);
    }

    public boolean exists(String repositoryName) {
        return operation(() -> {
            RepositoryName name = RepositoryName.parse(repositoryName);
            if (repositoriesByName.containsKey(name)) return true;
            GitStorage selected = storageByName.get(name);
            return selected != null && backingExists(name, selected);
        });
    }

    public Result<NativeGitRepository> find(String repositoryName) {
        return operation(() -> resolve(RepositoryName.parse(repositoryName), false));
    }

    public Result<NativeGitRepository> create(String repositoryName) {
        return operation(() -> resolve(RepositoryName.parse(repositoryName), true));
    }

    private Result<NativeGitRepository> resolve(RepositoryName name, boolean create) {
        NativeGitRepository registered = repositoriesByName.get(name);
        if (registered != null) {
            if (create) return alreadyExists(name);
            registered.refresh();
            return new Result.Success<>(registered);
        }
        GitStorage selected = storageByName.get(name);
        if (selected == null) {
            return new Result.Failure<>(create ? Result.FailureCode.NOT_SUPPORTED : Result.FailureCode.NOT_FOUND,
                    "Repository is not registered: " + name.value());
        }
        return resolve(name, selected, create);
    }

    public Result<NativeGitRepository> open(String name, GitStorage storage) {
        return operation(() -> resolve(RepositoryName.parse(name), storage, false));
    }

    public Result<NativeGitRepository> create(String name, GitStorage storage) {
        return operation(() -> resolve(RepositoryName.parse(name), storage, true));
    }

    private Result<NativeGitRepository> resolve(RepositoryName name, GitStorage selected, boolean create) {
        RepositoryKey key = new RepositoryKey(name.value(), selected);
        AtomicReference<Result<NativeGitRepository>> result = new AtomicReference<>();
        opened.compute(key, (ignored, existing) -> {
            if (existing != null) {
                result.set(create ? alreadyExists(name) : new Result.Success<>(existing));
                return existing;
            }
            Result<NativeGitRepository> value = create ? selected.create(name) : selected.open(name);
            result.set(value);
            return value instanceof Result.Success<NativeGitRepository> success ? success.value() : null;
        });
        return result.get();
    }

    private static Result<NativeGitRepository> alreadyExists(RepositoryName name) {
        return new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS,
                "Native repository already exists: " + name.value());
    }

    public boolean backingExists(String repositoryName, GitStorage storage) {
        return operation(() -> backingExists(RepositoryName.parse(repositoryName), storage));
    }

    private boolean backingExists(RepositoryName name, GitStorage storage) {
        return opened.containsKey(new RepositoryKey(name.value(), storage)) || storage.exists(name);
    }

    public List<RefUpdateResult> publishPack(String repositoryName, byte[] pack,
            List<RefUpdate> updates, boolean atomic, GitNativeRepositoryAccessHook accessHook)
            throws GitOperationException {
        return find(repositoryName)
                .valueOrFailure("Cannot open native repository " + repositoryName)
                .publishPack(pack, updates, atomic, accessHook);
    }

    public List<RefUpdateResult> publish(NativeGitRepository repository, Optional<PackChecksum> received,
            List<RefUpdate> updates, boolean atomic) {
        return repository.publishReceivedPack(received, updates, atomic);
    }

    @Override
    public synchronized void close() {
        lifecycle.writeLock().lock();
        try {
            if (closed) return;
            closed = true;
        } finally {
            lifecycle.writeLock().unlock();
        }

        LinkedHashSet<NativeGitRepository> owned = new LinkedHashSet<>(repositoriesByName.values());
        owned.addAll(opened.values());
        repositoriesByName.clear();
        opened.clear();
        storageByName = Map.of();
        RuntimeException failure = null;
        for (NativeGitRepository repository : owned) failure = closeResource(repository::close, failure);
        if (failure != null) throw failure;
    }

    private static RuntimeException closeResource(Runnable close, RuntimeException failure) {
        try {
            close.run();
        } catch (RuntimeException error) {
            if (failure == null) return error;
            if (failure != error) failure.addSuppressed(error);
        }
        return failure;
    }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("Repository provider is closed");
    }

    private <T> T operation(Supplier<T> action) {
        lifecycle.readLock().lock();
        try {
            requireOpen();
            return action.get();
        } finally {
            lifecycle.readLock().unlock();
        }
    }

    private record RepositoryKey(String name, GitStorage storage) {}
}
