package pro.deta.orion.git.proxy;

import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.decision.ConnectionFailureHandler;
import pro.deta.orion.decision.Decision;
import pro.deta.orion.decision.DecisionRequiredException;
import pro.deta.orion.git.client.GitSshClientTransport.HostKeyRejectedException;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcRevision;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/** Applies accepted proxy definitions and revokes replaced public handles. */
public final class GitProxyConfiguration {
    private final GitRepositories repositories;
    private final GitStorage defaultStorage;
    private final GitRepositoryFactory factory;
    private volatile Map<String, ProxyNativeGitRepository> activeBindings = Map.of();
    private volatile OrionDocumentRevision applied;
    private ConnectionFailureHandler connectionFailures;
    private BiFunction<ProxySshConnection, HostKeyRejectedException, Decision> hostKeyDecisions;

    public GitProxyConfiguration(GitRepositories repositories, GitStorage defaultStorage) {
        this.repositories = repositories;
        this.defaultStorage = defaultStorage;
        factory = new GitRepositoryFactory(repositories, defaultStorage, Map.of());
    }

    private ProxyNativeGitRepository configurationProxy() {
        NativeGitRepository registered = repositories.bootstrapRepository(
                RepositoryName.BOOTSTRAP_CONFIG).orElse(null);
        return registered instanceof ProxyNativeGitRepository proxy ? proxy : null;
    }

    public boolean referencesBootstrapRepository(String repositoryName) {
        for (String alias : List.of(RepositoryName.BOOTSTRAP_CONFIG, RepositoryName.BOOTSTRAP_MATERIAL_SET)) {
            NativeGitRepository repository = repositories.bootstrapRepository(alias).orElse(null);
            if (repository != null && repository.repositoryId().name().equals(repositoryName)) return true;
        }
        return false;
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
        repositories.finishBootstrap();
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
                    repository = factory.createProxy(cache, location, transport);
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
