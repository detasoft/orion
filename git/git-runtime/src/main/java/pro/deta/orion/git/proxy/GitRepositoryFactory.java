package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcRevision;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/** Opens, creates and owns Git repositories, sharing one instance per physical location. */
public final class GitRepositoryFactory implements AutoCloseable {
    public static final String CONFIGURATION_SOURCE = "configuration";
    public static final String MATERIAL_SOURCE = "material";
    private final ConcurrentMap<Object, NativeGitRepository> opened = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;
    private boolean bootstrapFixed;
    private final GitStorage defaultStorage;
    private final Path baseDir;
    private final Map<String, String> environment;
    private final BootstrapSecretResolver secrets;
    private final NativeBootstrapGitFetcher fetcher = new NativeBootstrapGitFetcher();
    private final NativeBootstrapGitPusher pusher = new NativeBootstrapGitPusher();

    public GitRepositoryFactory(Path baseDir, OrionEventManager events, Map<String, String> environment) {
        this(GitStorage.file(baseDir, events), environment, baseDir);
    }

    public GitRepositoryFactory(GitStorage defaultStorage,
            Map<String, String> environment) {
        this(defaultStorage, environment, Path.of(""));
    }

    public GitRepositoryFactory(GitStorage defaultStorage,
            Map<String, String> environment, Path baseDir) {
        this.defaultStorage = Objects.requireNonNull(defaultStorage);
        this.baseDir = baseDir.toAbsolutePath().normalize();
        this.environment = Map.copyOf(environment);
        secrets = new BootstrapSecretResolver(this.environment);
    }

    public GitStorage defaultStorage() {
        return defaultStorage;
    }

    public Result<NativeGitRepository> open(String url) {
        return operation(() -> local(url, false));
    }

    public Result<NativeGitRepository> create(String url, GitAuthorizer authorizer) {
        Objects.requireNonNull(authorizer, "authorizer");
        return operation(() -> {
            if (url.startsWith("local:")) return local(url, true);
            BootstrapGitLocation location = BootstrapGitLocation.proxy(url, authorizer.knownHosts());
            BootstrapGitTransportFactory transport = new BootstrapGitTransportFactory(authorizer, null, null, null);
            return new Result.Success<>(proxy(location.proxyName(), location, transport));
        });
    }

    private Result<NativeGitRepository> local(String url, boolean create) {
        if (!url.startsWith("local:")) throw new IllegalArgumentException("Expected a local: repository URL");
        String path = expandPath(url.substring("local:".length()));
        if (path.isBlank()) throw new IllegalArgumentException("Missing local repository path");
        Path directory = baseDir.resolve(path).normalize();
        return resolve(directory, create, () -> create
                ? GitStorage.createLocal(directory, defaultStorage.events())
                : GitStorage.openLocal(directory, defaultStorage.events()));
    }

    private String expandPath(String path) {
        StringBuilder expanded = new StringBuilder();
        int offset = 0;
        int start;
        while ((start = path.indexOf("${", offset)) >= 0) {
            int end = path.indexOf('}', start);
            if (end < 0 || !path.startsWith("${env:", start)) {
                throw new IllegalArgumentException("Invalid repository path placeholder");
            }
            String variable = path.substring(start + "${env:".length(), end);
            String value = environment.get(variable);
            if (variable.isBlank() || value == null || value.isBlank()) {
                throw new IllegalArgumentException("Environment variable " + variable + " is not set");
            }
            expanded.append(path, offset, start).append(value);
            offset = end + 1;
        }
        return expanded.append(path, offset, path.length()).toString();
    }

    public Result<NativeGitRepository> open(String name, GitStorage storage) {
        return operation(() -> resolve(RepositoryName.parse(name), storage, false));
    }

    public Result<NativeGitRepository> createBacking(String name, GitStorage storage) {
        return operation(() -> resolve(RepositoryName.parse(name), storage, true));
    }

    public boolean backingExists(String name, GitStorage storage) {
        return operation(() -> {
            RepositoryName parsed = RepositoryName.parse(name);
            return opened.containsKey(storage.repositoryKey(parsed)) || storage.exists(parsed);
        });
    }

    public synchronized Optional<GitFile> openBootstrap(
            String id, BootstrapSourceConfig source, GitRepositories repositories) {
        return operation(() -> bootstrapFile(id, source, repositories, false));
    }

    public synchronized Optional<GitFile> initializeBootstrap(
            String id, BootstrapSourceConfig source, GitRepositories repositories) {
        return operation(() -> bootstrapFile(id, source, repositories, true));
    }

    synchronized void finishBootstrap() {
        bootstrapFixed = true;
    }

    private Optional<GitFile> bootstrapFile(String id, BootstrapSourceConfig source,
            GitRepositories repositories, boolean allowMissing) {
        if (bootstrapFixed) throw new IllegalStateException("Bootstrap sources are fixed after activation");
        String alias = switch (id) {
            case CONFIGURATION_SOURCE -> RepositoryName.BOOTSTRAP_CONFIG;
            case MATERIAL_SOURCE -> RepositoryName.BOOTSTRAP_MATERIAL_SET;
            default -> throw new IllegalArgumentException("Unknown bootstrap source: " + id);
        };
        Objects.requireNonNull(source, "source");
        String location = Objects.requireNonNull(source.getLocation(), "location");
        String path = repositoryPath(source.getPath());
        BootstrapGitLocation remote = BootstrapGitLocation.resolve(
                CONFIGURATION_SOURCE.equals(id), source, allowMissing);
        if (remote == null && !location.startsWith("local:")) {
            source.selectedRef();
            return Optional.empty();
        }

        NativeGitRepository previous = repositories.registered(alias).orElse(null);
        NativeGitRepository repository;
        if (remote == null) {
            RepositoryName local = RepositoryName.parse(location.substring("local:".length()));
            if (local.isReserved()) {
                throw new IllegalArgumentException("Local bootstrap requires a native repository");
            }
            if (previous != null && !previous.name().equals(local.value())) {
                throw new IllegalStateException("Bootstrap source binding conflicts");
            }
            repository = allowMissing ? initialize(local.value())
                    : open(local.value(), defaultStorage)
                            .valueOrFailure("Cannot open Git repository");
        } else {
            ProxyNativeGitRepository proxy = existingProxy(id, previous, remote, repositories);
            if (proxy == null) {
                String cache = CONFIGURATION_SOURCE.equals(id) ? "bootstrap" : remote.proxyName();
                proxy = proxy(cache, remote, bootstrapTransport(secrets, repositories, id));
            }
            repository = previous == null ? proxy.named(alias) : proxy;
        }

        try {
            if (remote != null) repository.refresh();
            GitRef ref = repository.ref(remote == null ? source.selectedRef() : remote.refName());
            checkFile(id, ref, path, allowMissing);
            GitFile file = ref.file(path);
            if (previous == null) repositories.register(alias, repository);
            return Optional.of(file);
        } catch (RuntimeException failure) {
            if (previous == null && repository instanceof ProxyNativeGitRepository proxy) proxy.revoke();
            throw failure;
        }
    }

    private static ProxyNativeGitRepository existingProxy(
            String id, NativeGitRepository previous, BootstrapGitLocation remote,
            GitRepositories repositories) {
        ProxyNativeGitRepository proxy = null;
        if (previous != null) {
            if (!(previous instanceof ProxyNativeGitRepository existing)
                    || !existing.location().proxyName().equals(remote.proxyName())) {
                throw new IllegalStateException("Bootstrap source binding conflicts");
            }
            proxy = existing;
        } else if (MATERIAL_SOURCE.equals(id)) {
            NativeGitRepository configuration = repositories.registered(
                    RepositoryName.BOOTSTRAP_CONFIG).orElse(null);
            if (configuration instanceof ProxyNativeGitRepository shared
                    && shared.location().proxyName().equals(remote.proxyName())) {
                proxy = shared;
            }
        }
        if (proxy != null && !proxy.location().isBindingCompatibleWith(remote)) {
            throw new IllegalStateException("Bootstrap proxy binding configuration conflicts");
        }
        return proxy;
    }

    private static BootstrapGitTransportFactory bootstrapTransport(
            BootstrapSecretResolver secrets, GitRepositories repositories, String id) {
        return new BootstrapGitTransportFactory(secrets, location -> {
            if (MATERIAL_SOURCE.equals(id)) return List.of("keyMaterial");
            NativeGitRepository material = repositories.registered(
                    RepositoryName.BOOTSTRAP_MATERIAL_SET).orElse(null);
            if (material instanceof ProxyNativeGitRepository proxy && proxy.location().equals(location)) {
                return List.of("configuration", "keyMaterial");
            }
            return List.of("configuration");
        });
    }

    private static void checkFile(String id, GitRef ref, String path, boolean allowMissing) {
        try (GitFileAccess files = ref.openOrEmpty()) {
            if (files.baseRevision() instanceof VcRevision.Absent) {
                if (allowMissing) return;
                throw new IllegalStateException("Bootstrap source ref is unavailable: " + id);
            }
            files.entry(path).read((type, size, base, input) -> Boolean.TRUE);
        } catch (GitRepositoryFileNotFoundException failure) {
            if (allowMissing) return;
            throw new IllegalStateException("Bootstrap source path is unavailable: " + id);
        } catch (IOException failure) {
            throw new IllegalStateException("Bootstrap source path is unavailable: " + id, failure);
        }
    }

    ProxyNativeGitRepository proxy(String name, BootstrapGitLocation location,
            BootstrapGitTransportFactory transportFactory) {
        NativeGitRepository cache = initialize(name);
        return new ProxyNativeGitRepository(name, location, cache, transportFactory, fetcher, pusher);
    }

    private NativeGitRepository initialize(String name) {
        Result<NativeGitRepository> result = open(name, defaultStorage);
        if (result instanceof Result.Failure<NativeGitRepository> missing
                && missing.code() == Result.FailureCode.NOT_FOUND) {
            result = createBacking(name, defaultStorage);
            if (result instanceof Result.Failure<NativeGitRepository> raced
                    && raced.code() == Result.FailureCode.FILE_ALREADY_EXISTS) {
                result = open(name, defaultStorage);
            }
        }
        return result.valueOrFailure("Cannot initialize Git repository");
    }

    private Result<NativeGitRepository> resolve(RepositoryName name, GitStorage storage, boolean create) {
        Object key = storage.repositoryKey(name);
        Result<NativeGitRepository> result = resolve(key, create,
                () -> create ? storage.create(name) : storage.open(name));
        if (key instanceof Path && result instanceof Result.Success<NativeGitRepository> found
                && !name.value().equals(found.value().name())) {
            return new Result.Failure<>(Result.FailureCode.GENERAL, "Cannot open native repository: " + name,
                    new IllegalArgumentException("Repository name does not match its directory: "
                            + found.value().name()));
        }
        return result;
    }

    private Result<NativeGitRepository> resolve(Object key, boolean create,
            Supplier<Result<NativeGitRepository>> action) {
        AtomicReference<Result<NativeGitRepository>> result = new AtomicReference<>();
        opened.compute(key, (ignored, existing) -> {
            if (existing != null) {
                result.set(create
                        ? new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS,
                                "Native repository already exists: " + existing.name())
                        : new Result.Success<>(existing));
                return existing;
            }
            Result<NativeGitRepository> value = action.get();
            result.set(value);
            return value instanceof Result.Success<NativeGitRepository> success ? success.value() : null;
        });
        return result.get();
    }

    private <T> T operation(Supplier<T> action) {
        lifecycle.readLock().lock();
        try {
            if (closed) throw new IllegalStateException("Repository factory is closed");
            return action.get();
        } finally {
            lifecycle.readLock().unlock();
        }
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
        try {
            closeOpened();
        } finally {
            opened.clear();
        }
    }

    private void closeOpened() {
        RuntimeException failure = null;
        for (NativeGitRepository repository : opened.values()) {
            try {
                repository.close();
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }

    private static String repositoryPath(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Bootstrap source path must not be blank");
        }
        Path path = Path.of(value).normalize();
        if (path.isAbsolute() || path.startsWith("..") || path.toString().equals(".")) {
            throw new IllegalArgumentException("Bootstrap source path must stay inside the repository");
        }
        return path.toString().replace('\\', '/');
    }
}
