package pro.deta.orion.git.proxy;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.git.fileapi.GitFileEvents;

import pro.deta.orion.git.fileapi.GitFile;

import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.git.client.GitSshClientTransport.HostKeyRejectedException;
import java.util.function.BiFunction;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.Connection;
import pro.deta.orion.schema.orion.v2.ConnectionReference;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcRevision;

import java.nio.file.Path;
import java.io.IOException;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

/**
 * Selects native, S3, and proxy repositories. Close the provider to release its handles.
 * The provider then closes this factory to revoke bindings and release the backend.
 */
public final class NativeGitRepositoryFactory implements NativeGitRepositoryBackend {
    public static final String CONFIGURATION_SOURCE = "configuration";
    public static final String MATERIAL_SOURCE = "material";
    private boolean closed;

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            for (ProxyNativeGitRepository repository : provisionalBindings.values()) repository.revoke();
            for (ProxyNativeGitRepository repository : activeBindings.values()) repository.revoke();
            backend.close();
        } finally {
            provisionalBindings.clear();
            provisionalSources.clear();
            activeBindings = Map.of();
            bootstrapOverrides = Map.of();
        }
    }

    private final NativeGitRepositoryBackend backend;
    private final NativeGitRepositoryProvider provider;
    private final BootstrapGitTransportFactory transportFactory;
    private final BootstrapSecretResolver secretResolver;
    private final BootstrapGitFetcher fetcher;
    private final BootstrapGitPusher pusher;
    private final ConcurrentMap<String, ProxyNativeGitRepository> provisionalBindings =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> provisionalSources = new ConcurrentHashMap<>();
    private volatile Map<String, ProxyNativeGitRepository> activeBindings = Map.of();
    private volatile Map<RemoteAlias, ProxyNativeGitRepository> bootstrapOverrides = Map.of();
    private volatile boolean activePhase;
    private ConnectionFailureHandler connectionFailures;
    private BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions;

    public NativeGitRepositoryFactory(NativeGitRepositoryBackend backend) {
        this(
                backend,
                new BootstrapSecretResolver(System.getenv()),
                new NativeBootstrapGitFetcher(),
                new NativeBootstrapGitPusher());
    }

    public static NativeGitRepositoryFactory bootstrap(
            NativeGitRepositoryBackend backend,
            Map<String, String> environment) {
        return new NativeGitRepositoryFactory(
                backend,
                new BootstrapSecretResolver(environment),
                new NativeBootstrapGitFetcher(),
                new NativeBootstrapGitPusher());
    }

    NativeGitRepositoryFactory(
            NativeGitRepositoryBackend backend,
            BootstrapSecretResolver secretResolver,
            BootstrapGitFetcher fetcher,
            BootstrapGitPusher pusher) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.secretResolver = Objects.requireNonNull(secretResolver, "secretResolver");
        transportFactory = new BootstrapGitTransportFactory(
                this.secretResolver, this::bootstrapSections);
        this.fetcher = Objects.requireNonNull(fetcher, "fetcher");
        this.pusher = Objects.requireNonNull(pusher, "pusher");
        provider = new NativeGitRepositoryProvider(this);
    }

    public NativeGitRepositoryProvider provider() {
        return provider;
    }

    public NativeGitRepositoryBackend backend() {
        return backend;
    }

    public synchronized void connectionFailures(ConnectionFailureHandler handler,
            BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions) {
        if (activePhase) throw new IllegalStateException("Connection failure handler must precede activation");
        connectionFailures = Objects.requireNonNull(handler, "connection failure handler");
        this.hostKeyDecisions = Objects.requireNonNull(hostKeyDecisions, "host key decisions");
    }

    public synchronized Optional<String> resolveProvisional(
            String sourceId,
            BootstrapSourceConfig source,
            boolean allowMissing) {
        if (activePhase) {
            throw new IllegalStateException("Bootstrap source resolution requires the provisional phase");
        }
        String id = requireSourceId(sourceId);
        Objects.requireNonNull(source, "source");
        String location = Objects.requireNonNull(source.getLocation(), "location");
        String path = repositoryPath(source.getPath());
        if (CONFIGURATION_SOURCE.equals(id)) {
            ResourceLocation parsed = ResourceLocation.parse(location, "ACL repository");
            if (parsed.scheme() instanceof ResourceScheme.File
                    || parsed.scheme() instanceof ResourceScheme.Empty) {
                if (parsed.uri().getRawAuthority() != null || parsed.uri().getRawQuery() != null
                        || parsed.uri().getRawFragment() != null) {
                    throw new IllegalArgumentException(
                            "ACL file location must contain only a local repository path");
                }
                Path directory = Path.of(parsed.pathOrSchemeSpecificPart("ACL repository path is required"))
                        .toAbsolutePath().normalize();
                try {
                    GitFileClientTransport.openOrInitialize(directory, allowMissing);
                } catch (IOException failure) {
                    throw new IllegalStateException("Cannot initialize external ACL repository", failure);
                }
                BootstrapSourceConfig external = new BootstrapSourceConfig();
                external.setLocation("git+" + directory.toUri());
                external.setRef(source.selectedRef());
                external.setAuth(source.getAuth());
                source = external;
                location = external.getLocation();
            }
        }
        if (!BootstrapGitLocation.isRemote(location) && !location.startsWith("local:")) {
            refName(source.selectedRef());
            return Optional.empty();
        }

        boolean remote = BootstrapGitLocation.isRemote(location);
        BootstrapGitLocation remoteLocation = remote ? BootstrapGitLocation.parse(source) : null;
        boolean sourceAdded = !provisionalSources.containsKey(id);
        String repositoryName = remote
                ? prepareProvisional(id, source)
                : prepareLocal(id, location);
        String refName = remote ? remoteLocation.refName() : refName(source.selectedRef());
        try {
            NativeGitRepository repository = provider.openBacking(repositoryName, backend);
            VcRevision.Stored revision;
            try {
                revision = repository.ref(refName).head().orElse(null);
            } catch (IOException failure) {
                throw new IllegalStateException("Cannot read bootstrap source ref: " + id, failure);
            }
            if (revision == null) {
                if (allowMissing) {
                    return Optional.of(repositoryName);
                }
                throw new IllegalStateException("Bootstrap source ref is unavailable: " + id);
            }
            try (GitFileAccess operations = repository.openFiles(revision)) {
                try {
                    operations.entry(path).read((type, size, base, input) -> Boolean.TRUE);
                    return Optional.of(repositoryName);
                } catch (GitRepositoryFileNotFoundException error) {
                    if (allowMissing) {
                        return Optional.of(repositoryName);
                    }
                    throw new IllegalStateException("Bootstrap source path is unavailable: " + id);
                } catch (IOException error) {
                    throw new IllegalStateException("Bootstrap source path is unavailable: " + id);
                }
            }
        } catch (RuntimeException error) {
            if (sourceAdded) {
                provisionalSources.remove(id, repositoryName);
                if (remote && !provisionalSources.containsValue(repositoryName)) {
                    provisionalBindings.remove(repositoryName);
                }
            }
            throw error;
        }
    }

    public synchronized String prepareProvisional(
            String sourceId,
            BootstrapSourceConfig source) {
        if (activePhase) {
            throw new IllegalStateException("Bootstrap source resolution requires the provisional phase");
        }
        String id = requireSourceId(sourceId);
        BootstrapGitLocation location = BootstrapGitLocation.parse(source);
        ProxyNativeGitRepository bootstrap = provisionalBindings.get("bootstrap");
        String repositoryName = CONFIGURATION_SOURCE.equals(id)
                || bootstrap != null && bootstrap.location().proxyName().equals(location.proxyName())
                ? "bootstrap" : repositoryName(location.proxyName());
        String previousSource = provisionalSources.get(id);
        if (previousSource != null && !previousSource.equals(repositoryName)) {
            throw new IllegalStateException("Bootstrap source binding conflicts");
        }
        ProxyNativeGitRepository previousBinding = provisionalBindings.get(repositoryName);
        if (previousBinding != null && !previousBinding.location().proxyName().equals(location.proxyName())) {
            throw new IllegalStateException("Bootstrap source binding conflicts");
        }
        if (previousBinding != null && !previousBinding.location().isBindingCompatibleWith(location)) {
            throw new IllegalStateException("Bootstrap proxy binding configuration conflicts");
        }
        boolean sourceAdded = previousSource == null;
        provisionalSources.putIfAbsent(id, repositoryName);
        ProxyNativeGitRepository candidate = null;
        try {
            candidate = createProxy(repositoryName, location, transportFactory);
            ProxyNativeGitRepository binding = provisionalBindings.putIfAbsent(repositoryName, candidate);
            if (binding == null) {
                binding = candidate;
            }
            provider.bind(repositoryName, binding);
            binding.refresh();
            return repositoryName;
        } catch (RuntimeException error) {
            if (sourceAdded) {
                provisionalSources.remove(id, repositoryName);
            }
            if (candidate != null) {
                provisionalBindings.remove(repositoryName, candidate);
            }
            throw error;
        }
    }

    public SyncObservation syncObservation(GitProxyBinding binding, OrionDocument.SystemConfiguration system) {
        Objects.requireNonNull(binding, "proxy binding");
        ProxyNativeGitRepository proxy = bootstrapOverrides.get(binding.alias());
        if (proxy == null) {
            proxy = activeBindings.get(BootstrapGitLocation.persistent(binding, system).proxyName());
        }
        return proxy == null ? new SyncObservation(SyncStatus.NOT_CHECKED, null) : proxy.syncObservation();
    }

    public record SyncObservation(SyncStatus status, Instant observedAt) {
    }

    public enum SyncStatus {
        NOT_CHECKED, SUCCESS, UNAVAILABLE, AUTHENTICATION_FAILED, CONFLICT
    }

    public synchronized Result<SyncObservation> retry(RemoteAlias alias, Supplier<OrionDocument> current,
            ConfigurationSecrets secrets) {
        if (!activePhase) {
            throw new IllegalStateException("Proxy runtime is not active");
        }
        OrionDocument document = current.get();
        GitProxyBinding selected = null;
        for (GitProxyBinding binding : document.system().proxies()) {
            if (binding.alias().equals(alias)) {
                selected = binding;
            }
        }
        if (selected == null) {
            throw new IllegalArgumentException("Proxy alias is unavailable");
        }
        secrets.validate(document);
        BootstrapGitTransportFactory persistent = BootstrapGitTransportFactory.persistent(
                current, secrets, connectionFailures, hostKeyDecisions);
        Map<String, ProxyNativeGitRepository> previousBindings = activeBindings;
        Map<String, ProxyNativeGitRepository> candidate = new LinkedHashMap<>();
        for (GitProxyBinding binding : document.system().proxies()) {
            BootstrapGitLocation location = BootstrapGitLocation.persistent(binding, document.system());
            ProxyNativeGitRepository runtime = bootstrapOverrides.get(binding.alias());
            if (runtime == null) runtime = candidate.get(location.proxyName());
            if (runtime == null) runtime = previousBindings.get(location.proxyName());
            if (runtime == null) {
                runtime = createProxy(location.proxyName(), location, persistent);
            }
            addActiveBinding(candidate, binding, runtime);
        }
        ProxyNativeGitRepository bootstrap = previousBindings.get("bootstrap");
        if (bootstrap != null) candidate.put("bootstrap", bootstrap);
        retainDeferredInternalSources(previousBindings, candidate);
        installBindings(candidate);
        ProxyNativeGitRepository runtime = candidate.get(selected.publicRepositoryName());
        try {
            runtime.refresh();
        } catch (BootstrapGitProxyException failure) {
            if (failure.getCause() instanceof RejectedExecutionException) throw failure;
            return new Result.Failure<>(Result.FailureCode.GENERAL, failure.getMessage(), failure);
        }
        return Result.of(runtime.syncObservation());
    }

    public boolean isBootstrapSource(GitProxyBinding binding,
            OrionDocument.SystemConfiguration system) {
        ProxyNativeGitRepository runtime = bootstrapOverrides.get(binding.alias());
        return referencesBootstrapRepository(runtime == null
                ? BootstrapGitLocation.persistent(binding, system).proxyName() : runtime.repositoryName());
    }

    public Optional<String> bootstrapRepositoryName(String sourceId) {
        return Optional.ofNullable(provisionalSources.get(requireSourceId(sourceId)));
    }

    public boolean referencesBootstrapRepository(String repositoryName) {
        return provisionalSources.containsValue(repositoryName);
    }

    public static String sourceRefName(BootstrapSourceConfig source) {
        String location = Objects.requireNonNull(source.getLocation(), "location");
        return BootstrapGitLocation.isRemote(location)
                ? BootstrapGitLocation.parse(source).refName()
                : refName(source.selectedRef());
    }

    public synchronized void activate(Supplier<OrionDocument> current, ConfigurationSecrets secrets) {
        activate(current, secrets, false);
    }

    public synchronized void activate(Supplier<OrionDocument> current, ConfigurationSecrets secrets,
            boolean retainInternalBootstrapSources) {
        Objects.requireNonNull(current, "current configuration");
        Objects.requireNonNull(secrets, "configuration secrets");
        OrionDocument document = Objects.requireNonNull(current.get(), "configuration");
        secrets.validate(document);
        Map<RemoteAlias, ProxyNativeGitRepository> overrides = new LinkedHashMap<>();
        Map<String, ProxyNativeGitRepository> retainedSources = new LinkedHashMap<>();
        ProxyNativeGitRepository bootstrap = binding("bootstrap");
        if (bootstrap != null) retainedSources.put("bootstrap", bootstrap);
        if (activePhase) {
            for (GitProxyBinding binding : document.system().proxies()) {
                ProxyNativeGitRepository runtime = bootstrapOverrides.get(binding.alias());
                if (runtime != null) overrides.put(binding.alias(), runtime);
            }
        } else {
            Set<String> adopted = new HashSet<>();
            if (bootstrap != null) adopted.add("bootstrap");
            for (GitProxyBinding binding : document.system().proxies()) {
                adopted.add(BootstrapGitLocation.persistent(binding, document.system()).proxyName());
            }
            for (Map.Entry<String, String> source : provisionalSources.entrySet()) {
                if (bootstrapSection(source.getKey()) == null) continue;
                ProxyNativeGitRepository runtime = provisionalBindings.get(source.getValue());
                if (runtime == null || runtime.name().equals("bootstrap")) continue;
                GitProxyBinding binding = sourceBinding(document, source.getKey(), runtime.location());
                if (binding == null) continue;
                adopted.add(runtime.repositoryName());
                if (!bootstrapReplacement(binding, runtime.location(), document.system()).unchanged()) {
                    ProxyNativeGitRepository previous = overrides.putIfAbsent(binding.alias(), runtime);
                    if (previous != null && previous != runtime) {
                        throw new IllegalStateException("Bootstrap sources require distinct proxy aliases");
                    }
                }
            }
            if (!adopted.containsAll(provisionalBindings.keySet())) {
                if (!retainInternalBootstrapSources) {
                    throw new IllegalStateException(
                            "Bootstrap proxy sources must be adopted before activation");
                }
                for (Map.Entry<String, ProxyNativeGitRepository> entry : provisionalBindings.entrySet()) {
                    if (!adopted.contains(entry.getKey())) {
                        retainedSources.put(entry.getKey(), entry.getValue());
                    }
                }
            }
        }
        BootstrapGitTransportFactory persistent = BootstrapGitTransportFactory.persistent(
                current, secrets, connectionFailures, hostKeyDecisions);
        Map<String, ProxyNativeGitRepository> candidate = new LinkedHashMap<>();
        for (GitProxyBinding configured : document.system().proxies()) {
            BootstrapGitLocation location = BootstrapGitLocation.persistent(configured, document.system());
            ProxyNativeGitRepository runtime = overrides.get(configured.alias());
            if (runtime == null) runtime = candidate.get(location.proxyName());
            if (runtime == null) {
                runtime = createProxy(location.proxyName(), location, persistent);
                try {
                    runtime.refresh();
                } catch (BootstrapGitProxyException failure) {
                    if (!(failure.getCause() instanceof DecisionRequiredException)) throw failure;
                }
            }
            addActiveBinding(candidate, configured, runtime);
        }
        for (Map.Entry<String, ProxyNativeGitRepository> entry : retainedSources.entrySet()) {
            ProxyNativeGitRepository previous = candidate.putIfAbsent(entry.getKey(), entry.getValue());
            if (previous != null && previous != entry.getValue()) {
                throw new IllegalStateException("Bootstrap cache has conflicting proxy bindings");
            }
        }
        if (activePhase && retainInternalBootstrapSources) {
            retainDeferredInternalSources(activeBindings, candidate);
        }
        installBindings(candidate);
        bootstrapOverrides = Map.copyOf(overrides);
        activePhase = true;
    }

    private ProxyNativeGitRepository createProxy(String name, BootstrapGitLocation location,
            BootstrapGitTransportFactory transportFactory) {
        NativeGitRepository cache = provider.openBacking(name, backend);
        return new ProxyNativeGitRepository(name, location, cache, transportFactory, fetcher, pusher);
    }

    private void installBindings(Map<String, ProxyNativeGitRepository> candidate) {
        Map<String, ProxyNativeGitRepository> previous = activePhase ? activeBindings : provisionalBindings;
        for (Map.Entry<String, ProxyNativeGitRepository> entry : previous.entrySet()) {
            ProxyNativeGitRepository replacement = candidate.get(entry.getKey());
            ProxyNativeGitRepository existing = entry.getValue();
            if (replacement != null && existing.repositoryName().equals(replacement.repositoryName())) {
                existing.reconfigure(replacement);
                candidate.put(entry.getKey(), existing);
            } else {
                existing.revoke();
            }
        }
        activeBindings = Map.copyOf(candidate);
        for (String name : previous.keySet()) {
            if (!candidate.containsKey(name)) provider.unbind(name);
        }
        for (Map.Entry<String, ProxyNativeGitRepository> entry : candidate.entrySet()) {
            provider.bind(entry.getKey(), entry.getValue());
        }
    }

    private void addActiveBinding(Map<String, ProxyNativeGitRepository> candidate,
            GitProxyBinding configured, ProxyNativeGitRepository runtime) {
        if (provider.backingExists(configured.publicRepositoryName())
                || backend.exists(RepositoryName.parse(configured.publicRepositoryName()))) {
            throw new IllegalArgumentException("Proxy endpoint repository already exists");
        }
        if (candidate.containsKey(runtime.repositoryName())) {
            throw new IllegalStateException("Proxy bindings resolve to the same bootstrap repository");
        }
        candidate.put(runtime.repositoryName(), runtime);
        candidate.put(configured.publicRepositoryName(), runtime.named(configured.publicRepositoryName()));
    }

    private void retainDeferredInternalSources(Map<String, ProxyNativeGitRepository> previousBindings,
            Map<String, ProxyNativeGitRepository> candidate) {
        for (Map.Entry<String, ProxyNativeGitRepository> source : provisionalBindings.entrySet()) {
            if (previousBindings.get(source.getKey()) != source.getValue()) {
                continue;
            }
            boolean publicBinding = false;
            for (Map.Entry<String, ProxyNativeGitRepository> active : previousBindings.entrySet()) {
                if (isProxyEndpoint(active.getKey())
                        && active.getValue().repositoryName().equals(source.getValue().repositoryName())) {
                    publicBinding = true;
                    break;
                }
            }
            if (!publicBinding) {
                ProxyNativeGitRepository existing = candidate.putIfAbsent(source.getKey(), source.getValue());
                if (existing != null && existing != source.getValue()) {
                    throw new IllegalStateException("Bootstrap cache has conflicting proxy bindings");
                }
            }
        }
    }

    public synchronized OrionDocument adoptProvisional(OrionDocument document, ConfigurationSecrets secrets) {
        Objects.requireNonNull(document, "document");
        Objects.requireNonNull(secrets, "secrets");
        if (activePhase) {
            throw new IllegalStateException("Bootstrap proxy adoption requires the provisional phase");
        }
        secrets.validate(document);
        OrionDocument candidate = document;
        for (Map.Entry<String, String> source : new java.util.TreeMap<>(provisionalSources).entrySet()) {
            ProxyNativeGitRepository runtime = provisionalBindings.get(source.getValue());
            if (runtime == null || runtime.name().equals("bootstrap")) continue;
            BootstrapGitLocation location = runtime.location();
            boolean sameUpstream = false;
            for (GitProxyBinding binding : candidate.system().proxies()) {
                if (BootstrapGitLocation.persistent(binding, candidate.system()).proxyName()
                        .equals(location.proxyName())) {
                    sameUpstream = true;
                }
            }
            if (sameUpstream || bootstrapSection(source.getKey()) != null
                    && sourceBinding(candidate, source.getKey(), location) != null) continue;
            RemoteAlias alias = new RemoteAlias(source.getKey());
            for (GitProxyBinding binding : candidate.system().proxies()) {
                if (binding.alias().equals(alias)) {
                    throw new IllegalArgumentException("Bootstrap proxy alias is occupied");
                }
            }
            Optional<String> secret = location.credentialKind() == GitCredentialKind.NONE
                    ? Optional.empty() : Optional.of(alias.value() + "-credential");
            if (secret.isPresent()) {
                try (BootstrapSecret value = secretResolver.resolve(
                        "Remote Git credential", location.credentialReference())) {
                    candidate = secrets.createSystem(candidate, secret.orElseThrow(), value.copy());
                }
            }
            List<Connection> connections = new ArrayList<>(candidate.system().connections());
            GitProxyBinding.Source transport;
            if ("ssh".equals(location.remoteUri().getScheme())) {
                String name = alias.value() + "-ssh";
                connections.add(Connection.Ssh.fromUpstream(name, location.remoteUri(),
                        location.credentialKind(), secret, location.knownHosts()));
                transport = new GitProxyBinding.Ssh(
                        new ConnectionReference(ConnectionReference.Scope.SYSTEM, name),
                        location.remoteUri().getRawPath());
            } else {
                transport = new GitProxyBinding.Direct(location.remoteUri(), location.credentialKind(), secret,
                        Optional.ofNullable(location.credentialUsername()));
            }
            List<GitProxyBinding> bindings = new ArrayList<>(candidate.system().proxies());
            bindings.add(new GitProxyBinding(alias, transport, location.refName()));
            OrionDocument.SystemConfiguration system = candidate.system();
            candidate = new OrionDocument(new OrionDocument.SystemConfiguration(
                    system.accessControl(), system.https(), system.secrets(), bindings, connections,
                    system.oidcProviders(), system.invitations()),
                    candidate.organizations());
        }
        return candidate;
    }

    public record BootstrapChange(GitProxyBinding previous, GitProxyBinding replacement,
            Optional<Connection.Ssh> previousConnection, Optional<Connection.Ssh> replacementConnection) {
        public boolean unchanged() {
            return previous.equals(replacement) && previousConnection.equals(replacementConnection);
        }
    }

    public synchronized List<BootstrapChange> bootstrapChanges(OrionDocument document) {
        List<BootstrapChange> changes = new ArrayList<>();
        for (GitProxyBinding binding : document.system().proxies()) {
            ProxyNativeGitRepository runtime = bootstrapOverrides.get(binding.alias());
            if (runtime == null) continue;
            BootstrapChange change = bootstrapReplacement(binding, runtime.location(), document.system());
            if (!change.unchanged()) changes.add(change);
        }
        return List.copyOf(changes);
    }

    private BootstrapChange bootstrapReplacement(GitProxyBinding binding, BootstrapGitLocation location,
            OrionDocument.SystemConfiguration system) {
        if (binding.source() instanceof GitProxyBinding.Ssh ssh) {
            Connection.Ssh previous = binding.sshConnection(system);
            Connection.Ssh replacement = Connection.Ssh.fromUpstream(previous.name(), location.remoteUri(),
                    previous.credentialKind(), previous.secret(), transportFactory.knownHosts(location));
            return new BootstrapChange(binding, new GitProxyBinding(binding.alias(),
                    new GitProxyBinding.Ssh(ssh.connection(), location.remoteUri().getRawPath()),
                    location.refName()),
                    Optional.of(previous), Optional.of(replacement));
        }
        GitProxyBinding replacement = new GitProxyBinding(binding.alias(),
                new GitProxyBinding.Direct(location.remoteUri(), binding.credentialKind(system),
                        binding.secret(system), binding.username(system)), location.refName());
        return new BootstrapChange(binding, replacement, Optional.empty(), Optional.empty());
    }

    private static GitProxyBinding sourceBinding(OrionDocument document, String sourceId,
            BootstrapGitLocation location) {
        for (GitProxyBinding binding : document.system().proxies()) {
            if (binding.alias().value().equals(sourceId)) return binding;
        }
        for (GitProxyBinding binding : document.system().proxies()) {
            if (BootstrapGitLocation.persistent(binding, document.system()).proxyName()
                    .equals(location.proxyName())) return binding;
        }
        return null;
    }

    private List<String> bootstrapSections(BootstrapGitLocation location) {
        List<String> sections = new ArrayList<>();
        for (Map.Entry<String, String> source : provisionalSources.entrySet()) {
            String section = bootstrapSection(source.getKey());
            ProxyNativeGitRepository repository = provisionalBindings.get(source.getValue());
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

    private String prepareLocal(String sourceId, String location) {
        String repositoryName = repositoryName(location.substring("local:".length()));
        if (isBootstrapCache(repositoryName)) {
            throw new IllegalArgumentException("Bootstrap cache cannot be used as a local repository");
        }
        String previous = provisionalSources.putIfAbsent(sourceId, repositoryName);
        if (previous != null && !previous.equals(repositoryName)) {
            throw new IllegalStateException("Bootstrap source is already bound: " + sourceId);
        }
        provider.openBacking(repositoryName, backend);
        return repositoryName;
    }

    @Override
    public List<String> repositoryNames() {
        Map<String, ProxyNativeGitRepository> hidden = activePhase ? activeBindings : provisionalBindings;
        java.util.ArrayList<String> visible = new java.util.ArrayList<>();
        for (String repositoryName : backend.repositoryNames()) {
            if (!isBootstrapCache(repositoryName) && !hidden.containsKey(repositoryName)) {
                visible.add(repositoryName);
            }
        }
        return List.copyOf(visible);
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
    public NativeGitRepositoryBackend owner(RepositoryName name) {
        return isBootstrapCache(name.value()) || isProxyEndpoint(name.value()) ? this : backend.owner(name);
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
                && backend.exists(repositoryName);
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
        return backend.create(repositoryName);
    }

    public GitFileEvents fileEvents(
            String source, BootstrapSourceConfig configuration) {
        String repository = bootstrapRepositoryName(source).orElseThrow(() ->
                new IllegalArgumentException("Git file requires a resolved repository: " + source));
        return new GitFileEvents(new GitFile(
                provider(), repository, sourceRefName(configuration), repositoryPath(configuration.getPath())));
    }

    @Override
    public Result<NativeGitRepository> reuse(RepositoryName name, NativeGitRepository repository) {
        if (repository instanceof ProxyNativeGitRepository) return openRepository(name.value());
        return backend.reuse(name, repository);
    }

    private Result<NativeGitRepository> openRepository(String repositoryName) {
        String canonicalName = repositoryName(repositoryName);
        ProxyNativeGitRepository proxy = binding(canonicalName);
        if (proxy == null) {
            if (isBootstrapCache(canonicalName) || isProxyEndpoint(canonicalName)) {
                return new Result.Failure<>(Result.FailureCode.NOT_FOUND, "Bootstrap binding is unavailable");
            }
            return backend.open(RepositoryName.parse(canonicalName));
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
        if (activePhase) {
            return activeBindings.get(repositoryName);
        }
        return provisionalBindings.get(repositoryName);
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

    public static String repositoryPath(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Bootstrap source path must not be blank");
        }
        Path path = Path.of(value).normalize();
        if (path.isAbsolute() || path.startsWith("..") || path.toString().equals(".")) {
            throw new IllegalArgumentException("Bootstrap source path must stay inside the repository");
        }
        return path.toString().replace('\\', '/');
    }

    private static String refName(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Bootstrap source ref must not be blank");
        }
        return value.startsWith("refs/") ? value : "refs/heads/" + value;
    }
}
