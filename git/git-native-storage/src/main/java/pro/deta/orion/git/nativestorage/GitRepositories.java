package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.nativestorage.receive.GitNativeRepositoryAccessHook;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeSet;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/** Owns registered repositories and opens configured projects on demand. */
public class GitRepositories implements AutoCloseable {
    private final ConcurrentMap<String, NativeGitRepository> registrations = new ConcurrentHashMap<>();
    private final ConcurrentMap<RepositoryKey, NativeGitRepository> opened = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private volatile Map<String, GitStorage> projects;
    private boolean closed;

    /** Owns one storage and allows direct access to its ordinary repository names. */
    public static GitRepositories standalone(GitStorage storage) {
        Objects.requireNonNull(storage);
        return new GitRepositories() {
            @Override
            GitStorage standaloneStorage() {
                return storage;
            }
        };
    }

    GitStorage standaloneStorage() {
        return null;
    }

    public static GitRepositories file(Path rootDirectory, OrionEventManager events) {
        return standalone(GitStorage.file(rootDirectory, events));
    }

    public static GitRepositories inMemory(OrionEventManager events) {
        return standalone(GitStorage.inMemory(events));
    }

    public void registerProjects(Map<String, GitStorage> registrations) {
        Map<String, GitStorage> next = Map.copyOf(registrations);
        for (String name : next.keySet()) {
            if (!RepositoryName.parse(name).value().equals(name) || reserved(name)) {
                throw new IllegalArgumentException("Invalid project name: " + name);
            }
        }
        operation(() -> projects = next);
    }

    public void register(String name, NativeGitRepository repository) {
        operation(() -> registrations.put(RepositoryName.parse(name).value(), repository));
    }

    public void unregister(String name) {
        operation(() -> registrations.remove(RepositoryName.parse(name).value()));
    }

    public List<String> registeredProjects() {
        return operation(() -> {
            Map<String, GitStorage> snapshot = projects;
            TreeSet<String> names = new TreeSet<>();
            if (snapshot != null) {
                names.addAll(snapshot.keySet());
            } else if (standaloneStorage() != null) {
                GitStorage standalone = standaloneStorage();
                for (RepositoryKey key : opened.keySet()) {
                    if (key.storage() == standalone && !reserved(key.name())) names.add(key.name());
                }
            }
            for (String name : registrations.keySet()) {
                if (!reserved(name)) names.add(name);
            }
            return List.copyOf(names);
        });
    }

    private static boolean reserved(String name) {
        return RepositoryName.isBootstrap(name) || name.equals("bootstrap")
                || name.startsWith("bootstrap/proxy-") || name.startsWith("proxy/system/");
    }

    public boolean isPublicRepositoryName(String repositoryName) {
        String name = RepositoryName.parse(repositoryName).value();
        if (name.equals("bootstrap") || name.startsWith("bootstrap/proxy-")) return false;
        return !reserved(name) || registrations.containsKey(name);
    }

    public boolean isRegistered(String repositoryName) {
        String name = RepositoryName.parse(repositoryName).value();
        return registrations.containsKey(name) || storageFor(name) != null;
    }

    private GitStorage storageFor(String name) {
        if (reserved(name)) return null;
        Map<String, GitStorage> snapshot = projects;
        return snapshot == null ? standaloneStorage() : snapshot.get(name);
    }

    public boolean exists(String repositoryName) {
        return operation(() -> {
            RepositoryName name = RepositoryName.parse(repositoryName);
            if (registrations.containsKey(name.value())) return true;
            GitStorage selected = storageFor(name.value());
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
        NativeGitRepository registered = registrations.get(name.value());
        if (registered != null) {
            if (create) return alreadyExists(name);
            registered.refresh();
            return new Result.Success<>(registered);
        }
        GitStorage selected = storageFor(name.value());
        if (selected == null) {
            return new Result.Failure<>(create ? Result.FailureCode.NOT_SUPPORTED : Result.FailureCode.NOT_FOUND,
                    "Repository is not registered: " + name.value());
        }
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

    public NativeGitRepository openBacking(String repositoryName, GitStorage storage) {
        return operation(() -> {
            String name = RepositoryName.parse(repositoryName).value();
            return opened.computeIfAbsent(new RepositoryKey(name, storage), key -> storage.openOrCreate(name));
        });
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

        LinkedHashSet<NativeGitRepository> owned = new LinkedHashSet<>(registrations.values());
        owned.addAll(opened.values());
        registrations.clear();
        opened.clear();
        projects = Map.of();
        RuntimeException failure = null;
        for (NativeGitRepository repository : owned) failure = closeResource(repository::close, failure);
        GitStorage standalone = standaloneStorage();
        if (standalone != null) failure = closeResource(standalone::close, failure);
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
