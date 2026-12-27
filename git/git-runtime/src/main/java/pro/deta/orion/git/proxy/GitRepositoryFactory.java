package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.git.nativestorage.GitRepositoryFileNotFoundException;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;
import pro.deta.orion.util.VcRevision;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Opens Git repositories using explicit connection settings and the shared physical cache. */
public final class GitRepositoryFactory {
    public static final String CONFIGURATION_SOURCE = "configuration";
    public static final String MATERIAL_SOURCE = "material";
    private final GitRepositories provider;
    private final BootstrapGitTransportFactory transportFactory;
    private final BootstrapGitFetcher fetcher;
    private final BootstrapGitPusher pusher;
    private final ConcurrentMap<String, ProxyNativeGitRepository> bootstrapBindings =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, String> bootstrapSources = new ConcurrentHashMap<>();
    private boolean activated;

    public GitRepositoryFactory(GitRepositories repositories, Map<String, String> environment) {
        this(repositories, new BootstrapSecretResolver(environment),
                new NativeBootstrapGitFetcher(), new NativeBootstrapGitPusher());
    }

    GitRepositoryFactory(GitRepositories repositories, BootstrapSecretResolver secretResolver,
            BootstrapGitFetcher fetcher, BootstrapGitPusher pusher) {
        this.provider = Objects.requireNonNull(repositories);
        this.fetcher = fetcher;
        this.pusher = pusher;
        transportFactory = new BootstrapGitTransportFactory(secretResolver, this::bootstrapSections);
    }

    synchronized void finishBootstrap() {
        activated = true;
    }

    ProxyNativeGitRepository configurationProxy() {
        return bootstrapBindings.get("bootstrap");
    }

    public synchronized Optional<GitFile> resolveBootstrap(
            String sourceId,
            BootstrapSourceConfig source,
            boolean allowMissing, java.util.function.BiConsumer<String, NativeGitRepository> register) {
        if (activated) {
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
        if (remote == null && (isBootstrapCache(name) || isProxyEndpoint(name) || RepositoryName.isBootstrap(name))) {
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
            String alias = switch (id) {
                case CONFIGURATION_SOURCE -> RepositoryName.BOOTSTRAP_CONFIG;
                case MATERIAL_SOURCE -> RepositoryName.BOOTSTRAP_MATERIAL_SET;
                default -> name;
            };
            if (previous == null) {
                register.accept(alias, proxy == null || alias.equals(name) ? repository : proxy.named(alias));
            }
            return Optional.of(file);
        } catch (RuntimeException failure) {
            if (previous == null) bootstrapSources.remove(id, name);
            if (created && proxy != null) {
                bootstrapBindings.remove(name);
                proxy.revoke();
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

    @TestOnly
    public Optional<String> bootstrapRepositoryName(String sourceId) {
        return Optional.ofNullable(bootstrapSources.get(requireSourceId(sourceId)));
    }

    public boolean referencesBootstrapRepository(String repositoryName) {
        return bootstrapSources.containsValue(repositoryName);
    }

    ProxyNativeGitRepository createProxy(String name, BootstrapGitLocation location,
            BootstrapGitTransportFactory transportFactory) {
        NativeGitRepository cache = provider.openBacking(name);
        return new ProxyNativeGitRepository(name, location, cache, transportFactory, fetcher, pusher);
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

    private static boolean isBootstrapCache(String repositoryName) {
        return repositoryName.equals("bootstrap")
                || repositoryName.startsWith(BootstrapGitLocation.CACHE_PREFIX);
    }

    private static boolean isProxyEndpoint(String repositoryName) {
        return repositoryName.startsWith(GitProxyBinding.REPOSITORY_PREFIX);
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
