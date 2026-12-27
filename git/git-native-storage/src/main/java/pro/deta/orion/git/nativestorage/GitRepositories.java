package pro.deta.orion.git.nativestorage;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/** Holds ready repository instances by their registered names. */
public class GitRepositories implements AutoCloseable {
    private final ConcurrentMap<RepositoryName, NativeGitRepository> repositoriesByName =
            new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;

    public void register(String name, NativeGitRepository repository) {
        operation(() -> repositoriesByName.put(RepositoryName.parse(name), repository));
    }

    public void unregister(String name) {
        operation(() -> repositoriesByName.remove(RepositoryName.parse(name)));
    }

    public List<String> registeredNames() {
        return operation(() -> {
            TreeSet<String> names = new TreeSet<>();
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

    public Optional<NativeGitRepository> registered(String name) {
        return operation(() -> Optional.ofNullable(repositoriesByName.get(RepositoryName.parse(name))));
    }

    public boolean isRegistered(String name) {
        return registered(name).isPresent();
    }

    public Result<NativeGitRepository> find(String name) {
        return operation(() -> {
            NativeGitRepository repository = repositoriesByName.get(RepositoryName.parse(name));
            if (repository == null) {
                return new Result.Failure<>(Result.FailureCode.NOT_FOUND, "Repository is not registered: " + name);
            }
            repository.refresh();
            return new Result.Success<>(repository);
        });
    }

    @Override
    public void close() {
        close(List.of());
    }

    public synchronized void close(Iterable<NativeGitRepository> additional) {
        Set<NativeGitRepository> owned;
        lifecycle.writeLock().lock();
        try {
            closed = true;
            owned = new LinkedHashSet<>(repositoriesByName.values());
            repositoriesByName.clear();
        } finally {
            lifecycle.writeLock().unlock();
        }
        additional.forEach(owned::add);
        RuntimeException failure = null;
        for (NativeGitRepository repository : owned) {
            try {
                repository.close();
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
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
}
