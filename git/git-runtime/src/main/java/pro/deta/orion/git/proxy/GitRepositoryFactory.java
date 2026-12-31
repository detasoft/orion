package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.SshCredentials;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.bootstrap.config.location.S3Auth;
import pro.deta.orion.git.s3.S3RepositorySource;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.git.client.GitClientTransport;
import pro.deta.orion.git.client.GitTransportScheme;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcRevision;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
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
    /**
     * A bootstrap file source. {@code fixedCache} names the configuration cache; when it is null the source
     * gets one cache per location and reuses the configuration proxy for the same location.
     */
    public enum BootstrapSource {
        CONFIGURATION("configuration", RepositoryName.BOOTSTRAP_CONFIG, true, "bootstrap"),
        MATERIAL("material", RepositoryName.BOOTSTRAP_MATERIAL_SET, false, null);

        private final String id;
        private final String alias;
        private final boolean allowsDirectory;
        private final String fixedCache;

        BootstrapSource(String id, String alias, boolean allowsDirectory, String fixedCache) {
            this.id = id;
            this.alias = alias;
            this.allowsDirectory = allowsDirectory;
            this.fixedCache = fixedCache;
        }

        public String id() { return id; }

        public String alias() { return alias; }

        boolean allowsDirectory() { return allowsDirectory; }

        String fixedCache() { return fixedCache; }
    }
    private record StorageKey(String location, S3Auth credentials) {}

    private final ConcurrentMap<StorageKey, GitStorage> stores = new ConcurrentHashMap<>();
    private final Queue<Credentials> owned = new ConcurrentLinkedQueue<>();
    private final ConcurrentMap<Object, NativeGitRepository> opened = new ConcurrentHashMap<>();
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
    private boolean closed;
    private boolean bootstrapFixed;
    private final GitStorage defaultStorage;
    private final Path baseDir;
    private final Map<String, String> environment;
    private final BootstrapSecretResolver secrets;

    public GitRepositoryFactory(OrionEventManager events) {
        this(Path.of(""), events, Map.of());
    }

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
        return operation(() -> local(repositoryUri(url), false));
    }

    public Result<NativeGitRepository> create(String url) {
        return operation(() -> local(repositoryUri(url), true));
    }

    public Result<NativeGitRepository> create(String url, S3Auth credentials) {
        return stored(url, credentials, true);
    }

    public Result<NativeGitRepository> open(String url, S3Auth credentials) {
        return stored(url, credentials, false);
    }

    private Result<NativeGitRepository> stored(String url, S3Auth credentials, boolean create) {
        return operation(() -> {
            URI uri = GitUrl.parseUri(url);
            if (!credentials.supports(uri)) throw new IllegalArgumentException("Expected an S3 repository URL");
            if (uri.getFragment() == null) throw new IllegalArgumentException("Missing repository name");
            RepositoryName name = RepositoryName.parse(uri.getFragment());
            StorageKey key = new StorageKey(url.substring(0, url.indexOf('#')), credentials);
            GitStorage storage = stores.computeIfAbsent(key,
                    k -> S3RepositorySource.standalone(k.location(), k.credentials(), defaultStorage.events()));
            return resolve(name, storage, create);
        });
    }

    /** Creates a direct peer without contacting the remote. The factory takes ownership of the credentials on success. */
    public Result<GitRepository> create(String url, Credentials credentials) {
        Objects.requireNonNull(credentials, "credentials");
        return operation(() -> {
            URI uri = GitUrl.parseUri(url);
            GitTransportScheme scheme = requireTrust(uri, credentials);
            GitRepository peer = new GitClientRepository(uri,
                    GitClientTransport.forScheme(scheme, null, credentials), GitClientOptions.defaults());
            owned.add(credentials);
            return new Result.Success<>(peer);
        });
    }

    public Result<NativeGitRepository> createProxy(String url) {
        return createProxy(url, Credentials.none());
    }

    /** Creates a proxy without contacting the remote. The factory takes ownership of the credentials on success. */
    public Result<NativeGitRepository> createProxy(String url, Credentials credentials) {
        Objects.requireNonNull(credentials, "credentials");
        return operation(() -> {
            GitUrl remote = canonicalFile(GitUrl.proxy(GitUrl.parseUri(url)));
            NativeGitRepository proxy = create(proxyName(remote, ""), remote, bootstrapTransport(remote, credentials));
            owned.add(credentials);
            return new Result.Success<>(proxy);
        });
    }

    private static URI repositoryUri(String url) {
        // Placeholders are part of the local path, not URI syntax.
        return GitUrl.parseUri(url.replace("${", "$%7B").replace("}", "%7D"));
    }

    private Result<NativeGitRepository> local(URI uri, boolean create) {
        if (!"local".equalsIgnoreCase(uri.getScheme()) || uri.getRawAuthority() != null
                || uri.getRawFragment() != null || uri.getRawSchemeSpecificPart().contains("?")) {
            throw new IllegalArgumentException("Expected a local repository path");
        }
        Path directory = localDirectory(uri.isOpaque() ? uri.getSchemeSpecificPart() : uri.getPath());
        return resolve(directory, create, () -> create
                ? GitStorage.createLocal(directory, defaultStorage.events())
                : GitStorage.openLocal(directory, defaultStorage.events()));
    }

    /** Resolves a local directory: {@code ${env:NAME}} placeholders first, then the base directory. */
    private Path localDirectory(String path) {
        if (path == null || path.isBlank()) throw new IllegalArgumentException("Missing local repository path");
        return baseDir.resolve(expandPath(path)).normalize();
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

    public Result<NativeGitRepository> create(RepositoryName name, GitStorage storage) {
        return operation(() -> resolve(name, storage, true));
    }

    public boolean backingExists(String name, GitStorage storage) {
        return operation(() -> {
            RepositoryName parsed = RepositoryName.parse(name);
            return opened.containsKey(storage.repositoryKey(parsed)) || storage.exists(parsed);
        });
    }

    public synchronized Optional<GitFile> openBootstrap(
            BootstrapSource id, BootstrapSourceConfig source, GitRepositories repositories) {
        return operation(() -> bootstrapFile(id, source, repositories, false));
    }

    public synchronized Optional<GitFile> initializeBootstrap(
            BootstrapSource id, BootstrapSourceConfig source, GitRepositories repositories) {
        return operation(() -> bootstrapFile(id, source, repositories, true));
    }

    synchronized void finishBootstrap() {
        bootstrapFixed = true;
    }

    private Optional<GitFile> bootstrapFile(BootstrapSource id, BootstrapSourceConfig source,
            GitRepositories repositories, boolean allowMissing) {
        if (bootstrapFixed) throw new IllegalStateException("Bootstrap sources are fixed after activation");
        Objects.requireNonNull(id, "id");
        String alias = id.alias();
        if (repositories.isRegistered(alias)) {
            throw new IllegalStateException("Bootstrap source already registered: " + id.id());
        }
        Objects.requireNonNull(source, "source");
        URI location = GitUrl.parseUri(source.getLocation());
        String scheme = location.getScheme();
        boolean localSource = "local".equalsIgnoreCase(scheme);
        boolean directory = id.allowsDirectory() && (scheme == null || "file".equalsIgnoreCase(scheme));
        String refName = source.selectedRef();
        if (!localSource && !directory && !GitUrl.isRemote(location)) return Optional.empty();

        String path = repositoryPath(source.getPath());
        NativeGitRepository repository;
        if (localSource) {
            RepositoryName local = RepositoryName.parse(location.getRawSchemeSpecificPart());
            if (local.isReserved()) {
                throw new IllegalArgumentException("Local bootstrap requires a native repository");
            }
            repository = allowMissing ? initialize(local.value())
                    : open(local.value(), defaultStorage)
                            .valueOrFailure("Cannot open Git repository");
        } else {
            GitUrl remote = directory ? configurationDirectory(location, refName, allowMissing)
                    : canonicalFile(GitUrl.parse(location, refName));
            refName = remote.refName();
            Credentials credentials = RuntimeGitCredentials.bootstrap(remote, source, secrets);
            ProxyNativeGitRepository proxy = sharedProxy(id, remote, credentials, repositories);
            if (proxy == null) {
                String cache = id.fixedCache() != null ? id.fixedCache() : proxyName(remote, "yaml-");
                proxy = create(cache, remote, bootstrapTransport(remote, credentials));
            }
            repository = proxy.named(alias);
        }

        try {
            repository.refresh();
            GitRef ref = repository.ref(refName);
            checkFile(id, ref, path, allowMissing);
            GitFile file = ref.file(path);
            repositories.register(alias, repository);
            return Optional.of(file);
        } catch (RuntimeException failure) {
            if (repository instanceof ProxyNativeGitRepository proxy) proxy.revoke();
            throw failure;
        }
    }

    private GitUrl configurationDirectory(URI location, String refName, boolean allowMissing) {
        if (location.getRawAuthority() != null || location.getRawQuery() != null
                || location.getRawFragment() != null) {
            throw new IllegalArgumentException("Configuration file location must contain only a local repository path");
        }
        Path directory = localDirectory(location.isOpaque() ? location.getSchemeSpecificPart() : location.getPath());
        try {
            GitFileClientTransport.openOrInitialize(directory, allowMissing);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot initialize external configuration repository", failure);
        }
        return new GitUrl(directory.toUri(), refName);
    }

    private static GitUrl canonicalFile(GitUrl url) {
        if (!"file".equals(url.remoteUri().getScheme())) return url;
        return new GitUrl(GitProxyBinding.canonicalUpstream(url.remoteUri()), url.refName());
    }

    static String proxyName(GitUrl url) {
        return proxyName(canonicalFile(url), "");
    }

    private static String proxyName(GitUrl url, String prefix) {
        String key = url.remoteUri().toASCIIString() + "#" + url.refName();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return "bootstrap/proxy-" + prefix + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable", error);
        }
    }

    private static ProxyNativeGitRepository sharedProxy(
            BootstrapSource id, GitUrl remote, Credentials credentials, GitRepositories repositories) {
        if (id.fixedCache() != null) return null;
        NativeGitRepository configuration = repositories.registered(RepositoryName.BOOTSTRAP_CONFIG).orElse(null);
        if (!(configuration instanceof ProxyNativeGitRepository proxy) || !proxy.location().equals(remote)) {
            return null;
        }
        if (!proxy.credentials().equals(credentials)) {
            throw new IllegalStateException("Bootstrap proxy binding configuration conflicts");
        }
        return proxy;
    }

    private static BootstrapGitTransportFactory bootstrapTransport(GitUrl remote, Credentials credentials) {
        requireTrust(remote.remoteUri(), credentials);
        return new BootstrapGitTransportFactory(credentials);
    }

    /** Checks the address and SSH host trust before any secret is read. */
    private static GitTransportScheme requireTrust(URI uri, Credentials credentials) {
        GitTransportScheme scheme = GitClientTransport.validateRemote(uri, credentials);
        if (scheme == GitTransportScheme.SSH && (!(credentials instanceof SshCredentials ssh)
                || ssh.knownHosts().isEmpty())) {
            throw new IllegalArgumentException("SSH requires a trusted host key");
        }
        return scheme;
    }

    private static void checkFile(BootstrapSource id, GitRef ref, String path, boolean allowMissing) {
        try (GitFileAccess files = ref.openOrEmpty()) {
            if (files.baseRevision() instanceof VcRevision.Absent) {
                if (allowMissing) return;
                throw new IllegalStateException("Bootstrap source ref is unavailable: " + id.id());
            }
            files.entry(path).read((type, size, base, input) -> Boolean.TRUE);
        } catch (GitRepositoryFileNotFoundException failure) {
            if (allowMissing) return;
            throw new IllegalStateException("Bootstrap source path is unavailable: " + id.id());
        } catch (IOException failure) {
            throw new IllegalStateException("Bootstrap source path is unavailable: " + id.id(), failure);
        }
    }

    ProxyNativeGitRepository create(String name, GitUrl location,
            BootstrapGitTransportFactory transportFactory) {
        NativeGitRepository cache = initialize(name);
        return new ProxyNativeGitRepository(name, location, cache, transportFactory);
    }

    private NativeGitRepository initialize(String name) {
        Result<NativeGitRepository> result = open(name, defaultStorage);
        if (result instanceof Result.Failure<NativeGitRepository> missing
                && missing.code() == Result.FailureCode.NOT_FOUND) {
            result = create(RepositoryName.parse(name), defaultStorage);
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
            stores.clear();
            owned.clear();
        }
    }

    private void closeOpened() {
        RuntimeException failure = null;
        List<Runnable> cleanup = new ArrayList<>();
        opened.values().forEach(repository -> cleanup.add(repository::close));
        stores.values().forEach(storage -> cleanup.add(storage::close));
        owned.forEach(credentials -> cleanup.add(credentials::close));
        for (Runnable close : cleanup) {
            try {
                close.run();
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
