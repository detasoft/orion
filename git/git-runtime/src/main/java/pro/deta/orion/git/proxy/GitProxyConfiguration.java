package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.git.client.GitSshClientTransport.HostKeyRejectedException;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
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
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Opens bootstrap files and manages Git proxies across configuration revisions. */
public final class GitProxyConfiguration {
    public static final String CONFIGURATION_SOURCE = "configuration";
    public static final String MATERIAL_SOURCE = "material";
    private final GitRepositories repositories;
    private final GitStorage defaultStorage;
    private final BootstrapGitTransportFactory transportFactory;
    private final NativeBootstrapGitFetcher fetcher = new NativeBootstrapGitFetcher();
    private final NativeBootstrapGitPusher pusher = new NativeBootstrapGitPusher();
    private final Map<String, NativeGitRepository> bootstrap = new ConcurrentHashMap<>();
    private boolean activated;
    private volatile Map<String, ProxyNativeGitRepository> activeBindings = Map.of();
    private volatile OrionDocumentRevision applied;
    private ConnectionFailureHandler connectionFailures;
    private BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions;

    public GitProxyConfiguration(GitRepositories repositories, GitStorage defaultStorage,
            Map<String, String> environment) {
        this.repositories = Objects.requireNonNull(repositories);
        this.defaultStorage = Objects.requireNonNull(defaultStorage);
        transportFactory = new BootstrapGitTransportFactory(
                new BootstrapSecretResolver(environment), this::bootstrapSections);
    }

    private ProxyNativeGitRepository configurationProxy() {
        return bootstrap.get(CONFIGURATION_SOURCE) instanceof ProxyNativeGitRepository proxy ? proxy : null;
    }

    public synchronized Optional<GitFile> resolveBootstrap(
            String id,
            BootstrapSourceConfig source,
            boolean allowMissing) {
        if (activated) {
            throw new IllegalStateException("Bootstrap sources are fixed after activation");
        }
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

        NativeGitRepository previous = bootstrap.get(id);
        ProxyNativeGitRepository proxy = null;
        String name;
        if (remote == null) {
            RepositoryName local = RepositoryName.parse(location.substring("local:".length()));
            if (local.isReserved()) {
                throw new IllegalArgumentException("Local bootstrap requires a native repository");
            }
            name = local.value();
        } else {
            ProxyNativeGitRepository configuration = configurationProxy();
            if (CONFIGURATION_SOURCE.equals(id) || configuration != null
                    && configuration.location().proxyName().equals(remote.proxyName())) {
                name = "bootstrap";
                proxy = configuration;
            } else {
                name = remote.proxyName();
                if (previous instanceof ProxyNativeGitRepository existing) proxy = existing;
            }
        }
        if (previous != null && !previous.name().equals(name)) {
            throw new IllegalStateException("Bootstrap source binding conflicts");
        }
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
                repository = repositories.openBacking(name, defaultStorage);
            } else {
                if (created) {
                    proxy = createProxy(name, remote, transportFactory);
                }
                // SSH host verification needs the YAML section during the first fetch.
                bootstrap.put(id, proxy);
                proxy.refresh();
                repository = proxy;
            }
            GitRef ref = repository.ref(remote == null ? source.selectedRef() : remote.refName());
            checkFile(id, ref, path, allowMissing);
            GitFile file = ref.file(path);
            if (remote == null) bootstrap.put(id, repository);
            if (previous == null) {
                repositories.register(alias, proxy == null ? repository : proxy.named(alias));
            }
            return Optional.of(file);
        } catch (RuntimeException failure) {
            if (previous == null) bootstrap.remove(id);
            if (created && proxy != null) {
                proxy.revoke();
            }
            throw failure;
        }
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

    public boolean referencesBootstrapRepository(String repositoryName) {
        for (NativeGitRepository repository : bootstrap.values()) {
            if (repository.name().equals(repositoryName)) return true;
        }
        return false;
    }

    private ProxyNativeGitRepository createProxy(String name, BootstrapGitLocation location,
            BootstrapGitTransportFactory transportFactory) {
        NativeGitRepository cache = repositories.openBacking(name, defaultStorage);
        return new ProxyNativeGitRepository(name, location, cache, transportFactory, fetcher, pusher);
    }

    private List<String> bootstrapSections(BootstrapGitLocation location) {
        List<String> sections = new ArrayList<>();
        for (Map.Entry<String, NativeGitRepository> source : bootstrap.entrySet()) {
            if (source.getValue() instanceof ProxyNativeGitRepository proxy
                    && proxy.location().equals(location)) {
                sections.add(CONFIGURATION_SOURCE.equals(source.getKey()) ? "configuration" : "keyMaterial");
            }
        }
        sections.sort(String::compareTo);
        return sections;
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

    public boolean hasConfigurationProxy() {
        return configurationProxy() != null;
    }

    public synchronized void connectionFailures(ConnectionFailureHandler handler,
            BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions) {
        if (applied != null) {
            throw new IllegalStateException("Connection failure handler must precede activation");
        }
        connectionFailures = Objects.requireNonNull(handler, "connection failure handler");
        this.hostKeyDecisions = Objects.requireNonNull(hostKeyDecisions, "host key decisions");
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

    public synchronized void activate(Supplier<OrionDocumentRevision> current, ConfigurationSecrets secrets) {
        activated = true;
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
            if (!activeBindings.containsKey(name) && repositories.backingExists(name, defaultStorage)) {
                throw new IllegalArgumentException("Proxy endpoint repository already exists");
            }
            ProxyNativeGitRepository repository;
            if (binding.source() instanceof GitProxyBinding.Bootstrap) {
                repository = configurationProxy();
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
                    repository = createProxy(cache, location, transport);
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

    private void installBindings(Map<String, ProxyNativeGitRepository> candidate) {
        Map<String, ProxyNativeGitRepository> previous = activeBindings;
        for (Map.Entry<String, ProxyNativeGitRepository> entry : previous.entrySet()) {
            if (candidate.get(entry.getKey()) != entry.getValue()) entry.getValue().revoke();
        }
        activeBindings = Map.copyOf(candidate);
        for (String name : previous.keySet()) {
            if (!candidate.containsKey(name) && name.startsWith(GitProxyBinding.REPOSITORY_PREFIX)) {
                repositories.unregister(name);
            }
        }
        for (Map.Entry<String, ProxyNativeGitRepository> entry : candidate.entrySet()) {
            if (entry.getKey().startsWith(GitProxyBinding.REPOSITORY_PREFIX)
                    && previous.get(entry.getKey()) != entry.getValue()) {
                repositories.register(entry.getKey(), entry.getValue());
            }
        }
    }

}
