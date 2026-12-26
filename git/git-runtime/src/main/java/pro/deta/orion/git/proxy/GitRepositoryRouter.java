package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.git.client.GitSshClientTransport.HostKeyRejectedException;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.GitRepositorySource;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcRevision;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Keeps YAML sources open for the lifetime of the provider. Accepted XML revisions change
 * only the runtime routes. Closing the provider revokes both sets and releases the storage.
 */
public final class GitRepositoryRouter implements GitRepositorySource {
    public static final String CONFIGURATION_SOURCE = "configuration";
    public static final String MATERIAL_SOURCE = "material";
    private boolean closed;

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            for (ProxyNativeGitRepository repository : bootstrapBindings.values()) repository.revoke();
            for (ProxyNativeGitRepository repository : activeBindings.values()) repository.revoke();
            storage.close();
        } finally {
            bootstrapBindings.clear();
            bootstrapSources.clear();
            activeBindings = Map.of();
            applied = null;
        }
    }

    private final GitRepositorySource storage;
    private final NativeGitRepositoryProvider provider;
    private final BootstrapGitTransportFactory transportFactory;
    private final BootstrapGitFetcher fetcher;
    private final BootstrapGitPusher pusher;
    private final ConcurrentMap<String, ProxyNativeGitRepository> bootstrapBindings =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> bootstrapSources = new ConcurrentHashMap<>();
    private volatile Map<String, ProxyNativeGitRepository> activeBindings = Map.of();
    private volatile OrionDocumentRevision applied;
    private ConnectionFailureHandler connectionFailures;
    private BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions;

    public GitRepositoryRouter(GitRepositorySource storage) {
        this(
                storage,
                new BootstrapSecretResolver(System.getenv()),
                new NativeBootstrapGitFetcher(),
                new NativeBootstrapGitPusher());
    }

    public static GitRepositoryRouter bootstrap(
            GitRepositorySource storage,
            Map<String, String> environment) {
        return new GitRepositoryRouter(
                storage,
                new BootstrapSecretResolver(environment),
                new NativeBootstrapGitFetcher(),
                new NativeBootstrapGitPusher());
    }

    GitRepositoryRouter(
            GitRepositorySource storage,
            BootstrapSecretResolver secretResolver,
            BootstrapGitFetcher fetcher,
            BootstrapGitPusher pusher) {
        this.storage = Objects.requireNonNull(storage, "storage");
        transportFactory = new BootstrapGitTransportFactory(
                secretResolver, this::bootstrapSections);
        this.fetcher = Objects.requireNonNull(fetcher, "fetcher");
        this.pusher = Objects.requireNonNull(pusher, "pusher");
        provider = new NativeGitRepositoryProvider(this);
    }

    public NativeGitRepositoryProvider provider() {
        return provider;
    }

    public synchronized void connectionFailures(ConnectionFailureHandler handler,
            BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions) {
        if (applied != null) {
            throw new IllegalStateException("Connection failure handler must precede activation");
        }
        connectionFailures = Objects.requireNonNull(handler, "connection failure handler");
        this.hostKeyDecisions = Objects.requireNonNull(hostKeyDecisions, "host key decisions");
    }

    public synchronized Optional<GitFile> resolveBootstrap(
            String sourceId,
            BootstrapSourceConfig source,
            boolean allowMissing) {
        if (applied != null) {
            throw new IllegalStateException("Bootstrap sources are fixed after activation");
        }
        String id = requireSourceId(sourceId);
        Objects.requireNonNull(source, "source");
        String location = Objects.requireNonNull(source.getLocation(), "location");
        String path = repositoryPath(source.getPath());
        BootstrapGitLocation remote = remoteLocation(id, source, allowMissing);
        if (remote == null && !location.startsWith("local:")) {
            source.selectedRef();
            return Optional.empty();
        }

        String name = remote == null ? repositoryName(location.substring("local:".length()))
                : bootstrapName(id, remote);
        if (remote == null && (isBootstrapCache(name) || isProxyEndpoint(name))) {
            throw new IllegalArgumentException("Local bootstrap requires a native repository");
        }
        String previous = bootstrapSources.get(id);
        if (previous != null && !previous.equals(name)) {
            throw new IllegalStateException("Bootstrap source binding conflicts");
        }
        ProxyNativeGitRepository proxy = bootstrapBindings.get(name);
        if (proxy != null && !proxy.location().proxyName().equals(remote.proxyName())) {
            throw new IllegalStateException("Bootstrap source binding conflicts");
        }
        if (proxy != null && !proxy.location().isBindingCompatibleWith(remote)) {
            throw new IllegalStateException("Bootstrap proxy binding configuration conflicts");
        }
        boolean created = remote != null && proxy == null;
        try {
            NativeGitRepository repository;
            if (remote == null) {
                repository = provider.openBacking(name);
            } else {
                if (created) {
                    proxy = createProxy(name, remote, transportFactory);
                    bootstrapBindings.put(name, proxy);
                    provider.bind(name, proxy);
                }
                // SSH host verification needs the YAML section during the first fetch.
                bootstrapSources.put(id, name);
                proxy.refresh();
                repository = proxy;
            }
            GitRef ref = repository.ref(remote == null ? source.selectedRef() : remote.refName());
            checkFile(id, ref, path, allowMissing);
            GitFile file = ref.file(path);
            if (remote == null) bootstrapSources.put(id, name);
            return Optional.of(file);
        } catch (RuntimeException failure) {
            if (previous == null) bootstrapSources.remove(id, name);
            if (created && proxy != null) {
                bootstrapBindings.remove(name);
                proxy.revoke();
                try {
                    provider.unbind(name);
                } catch (RuntimeException cleanup) {
                    if (cleanup != failure) failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private static BootstrapGitLocation remoteLocation(
            String id, BootstrapSourceConfig source, boolean allowMissing) {
        String location = source.getLocation();
        if (BootstrapGitLocation.isRemote(location)) return BootstrapGitLocation.parse(source);
        if (!CONFIGURATION_SOURCE.equals(id)) return null;

        ResourceLocation parsed = ResourceLocation.parse(location, "Configuration repository");
        if (!(parsed.scheme() instanceof ResourceScheme.File || parsed.scheme() instanceof ResourceScheme.Empty)) {
            return null;
        }
        if (parsed.uri().getRawAuthority() != null || parsed.uri().getRawQuery() != null
                || parsed.uri().getRawFragment() != null) {
            throw new IllegalArgumentException("Configuration location must contain only a repository path");
        }
        Path directory = Path.of(parsed.pathOrSchemeSpecificPart("Configuration repository path is required"))
                .toAbsolutePath().normalize();
        try {
            GitFileClientTransport.openOrInitialize(directory, allowMissing);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot initialize external configuration repository", failure);
        }
        BootstrapSourceConfig external = new BootstrapSourceConfig();
        external.setLocation("git+" + directory.toUri());
        external.setRef(source.selectedRef());
        external.setAuth(source.getAuth());
        return BootstrapGitLocation.parse(external);
    }

    private String bootstrapName(String id, BootstrapGitLocation remote) {
        ProxyNativeGitRepository configuration = bootstrapBindings.get("bootstrap");
        if (CONFIGURATION_SOURCE.equals(id) || configuration != null
                && configuration.location().proxyName().equals(remote.proxyName())) {
            return "bootstrap";
        }
        return remote.proxyName();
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

    public boolean hasConfigurationProxy() {
        return bootstrapBindings.containsKey("bootstrap");
    }

    public boolean applied(VcRevision revision) {
        OrionDocumentRevision snapshot = applied;
        return snapshot != null && snapshot.revision().equals(revision);
    }

    public SyncObservation syncObservation(GitProxyBinding binding) {
        OrionDocumentRevision snapshot = applied;
        ProxyNativeGitRepository proxy = activeBindings.get(binding.publicRepositoryName());
        if (proxy == null || snapshot == null || !document(snapshot).system().proxies().contains(binding)) {
            return new SyncObservation(SyncStatus.NOT_CHECKED, null);
        }
        return proxy.syncObservation();
    }

    public record SyncObservation(SyncStatus status, Instant observedAt) {
    }

    public enum SyncStatus {
        NOT_CHECKED, SUCCESS, UNAVAILABLE, AUTHENTICATION_FAILED, CONFLICT
    }

    public synchronized Result<SyncObservation> retry(RemoteAlias alias) {
        String name = GitProxyBinding.REPOSITORY_PREFIX + alias.value();
        ProxyNativeGitRepository runtime = activeBindings.get(name);
        if (runtime == null) throw new IllegalArgumentException("Proxy alias is unavailable");
        try {
            runtime.refresh();
        } catch (BootstrapGitProxyException failure) {
            if (failure.getCause() instanceof RejectedExecutionException) throw failure;
            return new Result.Failure<>(Result.FailureCode.GENERAL, failure.getMessage(), failure);
        }
        return Result.of(runtime.syncObservation());
    }

    @TestOnly
    public Optional<String> bootstrapRepositoryName(String sourceId) {
        return Optional.ofNullable(bootstrapSources.get(requireSourceId(sourceId)));
    }

    public boolean referencesBootstrapRepository(String repositoryName) {
        return bootstrapSources.containsValue(repositoryName);
    }

    public synchronized void activate(Supplier<OrionDocumentRevision> current, ConfigurationSecrets secrets) {
        if (closed) throw new IllegalStateException("Repository router is closed");
        OrionDocumentRevision snapshot = current.get();
        if (applied(snapshot.revision())) return;
        OrionDocument.SystemConfiguration previous = applied == null ? null : document(applied).system();
        Map<String, ProxyNativeGitRepository> prepared = activeBindings;
        while (!applied(snapshot.revision())) {
            OrionDocument document = document(snapshot);
            secrets.validate(document);
            OrionDocument.SystemConfiguration system = document.system();
            try {
                prepared = prepareRoutes(document, previous, prepared, secrets);
            } catch (BootstrapGitProxyException failure) {
                OrionDocumentRevision latest = current.get();
                if (latest.revision().equals(snapshot.revision())) throw failure;
                snapshot = latest;
                continue;
            }
            previous = system;
            OrionDocumentRevision latest = current.get();
            if (latest.revision().equals(snapshot.revision())) {
                installBindings(prepared);
                applied = snapshot;
                return;
            }
            snapshot = latest;
        }
    }

    private Map<String, ProxyNativeGitRepository> prepareRoutes(
            OrionDocument document, OrionDocument.SystemConfiguration previous,
            Map<String, ProxyNativeGitRepository> prepared, ConfigurationSecrets secrets) {
        OrionDocument.SystemConfiguration system = document.system();
        Map<String, ProxyNativeGitRepository> routes = new LinkedHashMap<>();
        for (GitProxyBinding binding : system.proxies()) {
            String name = binding.publicRepositoryName();
            if (!activeBindings.containsKey(name)
                    && (provider.backingExists(name) || storage.exists(RepositoryName.parse(name)))) {
                throw new IllegalArgumentException("Proxy endpoint repository already exists");
            }
            ProxyNativeGitRepository repository;
            if (binding.source() instanceof GitProxyBinding.Bootstrap) {
                repository = bootstrapBindings.get("bootstrap");
                if (repository == null) {
                    throw new IllegalArgumentException("Configuration requires a bootstrap proxy");
                }
            } else {
                BootstrapGitLocation location = BootstrapGitLocation.persistent(binding, system);
                String cache = location.proxyName();
                repository = prepared.get(cache);
                if (repository == null || connectionChanged(binding, previous, system)) {
                    GitAuthorizer authorizer = GitAuthorizerFactory.create(location,
                            () -> secrets.resolveSystem(document, location.credentialReference()));
                    ProxySshConnection ssh = binding.source() instanceof GitProxyBinding.Ssh
                            ? new ProxySshConnection(binding, binding.sshConnection(system)) : null;
                    BootstrapGitTransportFactory transport = new BootstrapGitTransportFactory(
                            authorizer, ssh, connectionFailures, hostKeyDecisions);
                    ProxyNativeGitRepository existing = activeBindings.get(cache);
                    if (existing == null) {
                        repository = createProxy(cache, location, transport);
                        provider.unbind(cache);
                    } else {
                        repository = new ProxyNativeGitRepository(cache, location, existing.eventSource(),
                                transport, fetcher, pusher);
                    }
                    refresh(repository);
                }
                routes.put(cache, repository);
            }
            ProxyNativeGitRepository alias = activeBindings.get(name);
            routes.put(name, alias != null && alias.names(repository)
                    ? alias : repository.named(name));
        }
        return routes;
    }

    private static boolean connectionChanged(GitProxyBinding binding,
            OrionDocument.SystemConfiguration previous, OrionDocument.SystemConfiguration system) {
        if (!previous.proxies().contains(binding)) return true;
        if (binding.source() instanceof GitProxyBinding.Ssh
                && !binding.sshConnection(previous).equals(binding.sshConnection(system))) return true;
        String id = binding.secret(system).orElse(null);
        if (id == null) return false;
        for (ConfigurationSecret secret : system.secrets()) {
            if (secret.id().equals(id)) return !previous.secrets().contains(secret);
        }
        throw new IllegalStateException("Missing proxy secret");
    }

    private void refresh(ProxyNativeGitRepository repository) {
        try {
            repository.refresh();
        } catch (BootstrapGitProxyException failure) {
            if (failure.getCause() instanceof RejectedExecutionException
                    || applied == null && !(failure.getCause() instanceof DecisionRequiredException)) {
                throw failure;
            }
            // A failed route remains observable and retryable without keeping removed aliases alive.
        }
    }

    private static OrionDocument document(OrionDocumentRevision snapshot) {
        return snapshot.result().valueOrFailure("Cannot read Git configuration");
    }

    private ProxyNativeGitRepository createProxy(String name, BootstrapGitLocation location,
            BootstrapGitTransportFactory transportFactory) {
        NativeGitRepository cache = provider.openBacking(name);
        return new ProxyNativeGitRepository(name, location, cache, transportFactory, fetcher, pusher);
    }

    private void installBindings(Map<String, ProxyNativeGitRepository> candidate) {
        Map<String, ProxyNativeGitRepository> previous = activeBindings;
        for (Map.Entry<String, ProxyNativeGitRepository> entry : previous.entrySet()) {
            if (candidate.get(entry.getKey()) != entry.getValue()) entry.getValue().revoke();
        }
        activeBindings = Map.copyOf(candidate);
        for (String name : previous.keySet()) {
            if (!candidate.containsKey(name)) provider.unbind(name);
        }
        for (Map.Entry<String, ProxyNativeGitRepository> entry : candidate.entrySet()) {
            if (previous.get(entry.getKey()) != entry.getValue()) {
                provider.bind(entry.getKey(), entry.getValue());
            }
        }
    }

    private List<String> bootstrapSections(BootstrapGitLocation location) {
        List<String> sections = new ArrayList<>();
        for (Map.Entry<String, String> source : bootstrapSources.entrySet()) {
            String section = bootstrapSection(source.getKey());
            ProxyNativeGitRepository repository = bootstrapBindings.get(source.getValue());
            if (section != null && repository != null && repository.location().equals(location)) {
                sections.add(section);
            }
        }
        sections.sort(String::compareTo);
        return sections;
    }

    private static String bootstrapSection(String sourceId) {
        return switch (sourceId) {
            case CONFIGURATION_SOURCE -> "configuration";
            case MATERIAL_SOURCE -> "keyMaterial";
            default -> null;
        };
    }

    @Override
    public boolean visible(RepositoryName repositoryName) {
        return !isBootstrapCache(repositoryName.value()) && !isProxyEndpoint(repositoryName.value());
    }

    @Override
    public boolean retainedAvailable(RepositoryName repositoryName) {
        String name = repositoryName.value();
        return !isBootstrapCache(name) && !isProxyEndpoint(name) || binding(name) != null;
    }

    @Override
    public GitRepositorySource defaultSource() {
        return storage.defaultSource();
    }

    @Override
    public GitRepositorySource sourceFor(RepositoryName name) {
        return isBootstrapCache(name.value()) || isProxyEndpoint(name.value()) ? this : storage.sourceFor(name);
    }

    @Override
    public boolean isPublicRepositoryName(String repositoryName) {
        String name = repositoryName(repositoryName);
        return !isBootstrapCache(name) && (!isProxyEndpoint(name) || activeBindings.containsKey(name));
    }

    @Override
    public boolean exists(RepositoryName repositoryName) {
        String canonicalName = repositoryName.value();
        ProxyNativeGitRepository proxy = binding(canonicalName);
        if (proxy != null) {
            return provider.backingExists(proxy.repositoryName());
        }
        return !isBootstrapCache(canonicalName) && !isProxyEndpoint(canonicalName)
                && storage.exists(repositoryName);
    }

    @Override
    public Result<NativeGitRepository> open(RepositoryName repositoryName) {
        return openRepository(repositoryName.value());
    }

    @Override
    public Result<NativeGitRepository> create(RepositoryName repositoryName) {
        String canonicalName = repositoryName.value();
        if (isBootstrapCache(canonicalName)) {
            return new Result.Failure<>(Result.FailureCode.NOT_SUPPORTED, "Bootstrap cache is internal");
        }
        if (isProxyEndpoint(canonicalName)) {
            return new Result.Failure<>(Result.FailureCode.NOT_SUPPORTED, "Proxy endpoints require a binding");
        }
        return storage.create(repositoryName);
    }

    @Override
    public Result<NativeGitRepository> reuse(RepositoryName name, NativeGitRepository repository) {
        if (repository instanceof ProxyNativeGitRepository) return openRepository(name.value());
        return storage.reuse(name, repository);
    }

    private Result<NativeGitRepository> openRepository(String repositoryName) {
        String canonicalName = repositoryName(repositoryName);
        ProxyNativeGitRepository proxy = binding(canonicalName);
        if (proxy == null) {
            if (isBootstrapCache(canonicalName) || isProxyEndpoint(canonicalName)) {
                return new Result.Failure<>(Result.FailureCode.NOT_FOUND, "Bootstrap binding is unavailable");
            }
            return storage.open(RepositoryName.parse(canonicalName));
        }
        proxy.refresh();
        return provider.backingExists(proxy.repositoryName())
                ? new Result.Success<>(proxy)
                : new Result.Failure<>(Result.FailureCode.NOT_FOUND, "Proxy cache is unavailable");
    }

    private static boolean isBootstrapCache(String repositoryName) {
        return repositoryName.equals("bootstrap")
                || repositoryName.startsWith(BootstrapGitLocation.CACHE_PREFIX);
    }

    private static boolean isProxyEndpoint(String repositoryName) {
        return repositoryName.startsWith(GitProxyBinding.REPOSITORY_PREFIX);
    }

    private ProxyNativeGitRepository binding(String repositoryName) {
        ProxyNativeGitRepository bootstrap = bootstrapBindings.get(repositoryName);
        return bootstrap == null ? activeBindings.get(repositoryName) : bootstrap;
    }

    private static String requireSourceId(String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            throw new IllegalArgumentException("sourceId must not be blank");
        }
        return sourceId;
    }

    private static String repositoryName(String value) {
        return RepositoryName.parse(value).value();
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
