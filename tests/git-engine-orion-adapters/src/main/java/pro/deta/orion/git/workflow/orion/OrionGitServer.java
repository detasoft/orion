package pro.deta.orion.git.workflow.orion;

import pro.deta.orion.git.nativestorage.GitStorage;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.common.session.Session;
import org.apache.sshd.common.session.SessionListener;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.UserAuthNoneFactory;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.transport.RefSpec;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.git.client.GitTransportScheme;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.workflow.GitCapability;
import pro.deta.orion.git.workflow.GitClients;
import pro.deta.orion.git.workflow.GitRemoteRepository;
import pro.deta.orion.git.workflow.GitServer;
import pro.deta.orion.git.workflow.RepositorySnapshot;
import pro.deta.orion.internal.OrionExecutor;
import pro.deta.orion.internal.OrionThreadFactory;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.bootstrap.config.GitTransportConfig;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.transport.git.DefaultGitNativeRepositoryService;
import pro.deta.orion.transport.git.GitNativeTransportService;
import pro.deta.orion.transport.git.GitSshTransportService;
import pro.deta.orion.transport.git.ssh.SshCommandFactory;
import pro.deta.orion.transport.http.OrionAuthorizationFilter;
import pro.deta.orion.transport.http.OrionGitRoute;
import pro.deta.orion.transport.http.OrionHttpResponseWriter;
import pro.deta.orion.transport.http.OrionHttpRouteRegistry;
import pro.deta.orion.transport.http.OrionHttpRouteServlet;
import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.SshCredentials;
import pro.deta.orion.util.Result;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static pro.deta.orion.git.client.GitTransportScheme.GIT;
import static pro.deta.orion.git.client.GitTransportScheme.HTTP;
import static pro.deta.orion.git.client.GitTransportScheme.SSH;

final class OrionGitServer implements GitServer {
    private static final String MAIN_REF = "refs/heads/main";
    /** One host key for every Orion SSH test server in the JVM, so clients created separately can pin it. */
    private static final KeyPair SSH_HOST_KEY = generateHostKey();

    private final GitTransportScheme transport;
    private volatile InternalUserImpl authenticatedUser = matrixUser();
    private Server http;
    private SshServer ssh;
    private OrionExecutor executor;

    private final Map<String, GitStorage> projects = new LinkedHashMap<>();
    private final Map<String, Git> observers = new LinkedHashMap<>();
    private Path root;
    private Path storageRoot;
    private GitStorage storage;
    private GitProjectConfiguration provider;
    private GitNativeTransportService service;
    private int boundPort;
    private boolean closed;

    OrionGitServer() {
        this(GIT);
    }

    OrionGitServer(GitTransportScheme transport) {
        this.transport = Objects.requireNonNull(transport, "transport");
        if (transport != GIT && transport != HTTP && transport != SSH) {
            throw new IllegalArgumentException("Unsupported matrix server transport: " + transport);
        }
    }

    @Override
    public String name() {
        return transport == GIT ? "orion" : "orion-" + transport.name().toLowerCase(Locale.ROOT);
    }

    @Override
    public Set<GitCapability> capabilities() {
        return OrionGitEngines.SERVER_CAPABILITIES;
    }

    @Override
    public synchronized GitRemoteRepository createRemoteRepository(Path directory, String repositoryName) {
        requireOpen("provision a repository");
        requireRepositoryName(repositoryName);
        Path requestedRoot = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        if (root != null && !root.equals(requestedRoot)) {
            throw new IllegalArgumentException("Orion repositories must share one isolated root");
        }
        if (root == null) {
            start(requestedRoot);
        }
        String name = registerProject(repositoryName);
        success(provider.create(name), "provision " + repositoryName);
        return remoteRepository(repositoryName);
    }

    @Override
    public synchronized GitRemoteRepository missingRemoteRepository(Path directory, String repositoryName) {
        requireOpen("declare a missing repository");
        requireRepositoryName(repositoryName);
        Path requestedRoot = Objects.requireNonNull(directory, "directory").toAbsolutePath().normalize();
        if (root != null && !root.equals(requestedRoot)) {
            throw new IllegalArgumentException("Orion repositories must share one isolated root");
        }
        if (root == null) {
            start(requestedRoot);
        }
        registerProject(repositoryName);
        return remoteRepository(repositoryName);
    }

    private String registerProject(String repositoryName) {
        String name = RepositoryName.fromGitPath(repositoryName).value();
        projects.put(name, storage);
        provider.bindForTests(projects);
        return name;
    }

    @Override
    public synchronized RepositorySnapshot snapshot(GitRemoteRepository remote) throws Exception {
        requireOpen("capture a snapshot");
        NativeGitRepository repository = repository(remote);
        if (repository.refs().isEmpty()) {
            return RepositorySnapshot.of(MAIN_REF, Map.of(), Map.of());
        }
        Git observation = observer(remote);
        observation.fetch()
                .setRemote(remote.uri())
                .setTransportConfigCallback(GitClients.allowAllSsh())
                .setRemoveDeletedRefs(true)
                .setRefSpecs(
                        new RefSpec("+refs/heads/*:refs/heads/*"),
                        new RefSpec("+refs/tags/*:refs/tags/*"))
                .call();
        return RepositorySnapshot.capture(observation.getRepository());
    }

    private Git observer(GitRemoteRepository remote) throws Exception {
        Git observation = observers.get(remote.uri());
        if (observation != null) {
            return observation;
        }
        Path observer = Files.createTempDirectory(root, ".orion-jgit-observer-");
        try {
            observation = Git.init()
                    .setBare(true)
                    .setInitialBranch("main")
                    .setDirectory(observer.toFile())
                    .call();
            observation.getRepository().getConfig().setInt("gc", null, "auto", 0);
            observation.getRepository().getConfig().save();
            observers.put(remote.uri(), observation);
            return observation;
        } catch (Exception | Error error) {
            if (observation != null) {
                observation.close();
            }
            try {
                deleteRecursively(observer);
            } catch (IOException cleanupError) {
                error.addSuppressed(cleanupError);
            }
            throw error;
        }
    }

    @Override
    public synchronized String diagnostics() {
        if (boundPort == 0) {
            return "Orion native Git server; running=false; closed=" + closed
                    + "; storage=uninitialized";
        }
        return "Orion native Git server; endpoint=127.0.0.1:" + boundPort
                + "; running=" + running()
                + "; closed=" + closed
                + "; storage=" + storageRoot;
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        Exception failure = null;
        try {
            if (service != null) {
                service.onStop();
            }
            if (http != null) {
                http.stop();
            }
            if (ssh != null) {
                ssh.stop(true);
            }
        } catch (Exception stopFailure) {
            failure = stopFailure;
        } finally {
            if (executor != null) {
                executor.shutdownNow();
            }
            try {
                if (provider != null) provider.close();
            } catch (RuntimeException cleanupFailure) {
                if (failure == null) failure = cleanupFailure;
                else failure.addSuppressed(cleanupFailure);
            }
            projects.clear();
            try {
                closeObservers();
            } catch (IOException cleanupFailure) {
                if (failure == null) {
                    failure = cleanupFailure;
                } else {
                    failure.addSuppressed(cleanupFailure);
                }
            }
        }
        if (failure != null) {
            throw new IllegalStateException("Cannot stop matrix server", failure);
        }
    }

    private void closeObservers() throws IOException {
        IOException[] failure = new IOException[1];
        for (Git observation : observers.values()) {
            Path directory = observation.getRepository().getDirectory().toPath();
            observation.close();
            try {
                deleteRecursively(directory);
            } catch (IOException cleanupFailure) {
                record(cleanupFailure, failure);
            }
        }
        observers.clear();
        if (failure[0] != null) {
            throw failure[0];
        }
    }

    private void requireOpen(String operation) {
        if (closed) {
            throw new IllegalStateException("Cannot " + operation + ": Orion Git server is closed");
        }
    }

    private void start(Path requestedRoot) {
        root = requestedRoot;
        storageRoot = root.resolve(".orion-native-storage");
        storage = GitStorage.file(storageRoot, new pro.deta.orion.event.OrionEventManager());
        provider = GitProjectConfiguration.forTests(storage);
        if (transport != GIT) {
            try {
                startAllowAllTransport();
                return;
            } catch (Exception failure) {
                close();
                throw new IllegalStateException("Cannot start matrix " + transport + " server", failure);
            }
        }
        GitTransportConfig config = new GitTransportConfig("127.0.0.1", 0);
        config.setEnabled(true);
        service = new GitNativeTransportService(
                config,
                new DefaultGitNativeRepositoryService(provider));
        service.onStart();
        if (!service.isRunning() || service.boundPort() <= 0) {
            throw new IllegalStateException("Orion native Git server failed to start on loopback port zero");
        }
        boundPort = service.boundPort();
    }

    private boolean running() {
        if (service != null) {
            return service.isRunning();
        }
        return http != null ? http.isRunning() : ssh != null && ssh.isStarted();
    }

    /**
     * Credentials that pin the shared test host key. The server accepts the "none" method for system Git clients,
     * so the password is never checked.
     */
    static Credentials sshCredentials() {
        return SshCredentials.password("unused".toCharArray(), Set.of(PublicKeyEntry.toString(SSH_HOST_KEY.getPublic())));
    }

    private static KeyPair generateHostKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(256);
            return generator.generateKeyPair();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot generate SSH host key", failure);
        }
    }

    private static InternalUserImpl matrixUser() {
        Grant grant = new Grant("matrix", List.of(
                new GrantExpression(GrantKey.REPOSITORY, "*"),
                new GrantExpression(GrantKey.READ_WRITE, "true"),
                new GrantExpression(GrantKey.CREATE, "true"),
                new GrantExpression(GrantKey.FORCE, "true")));
        return new InternalUserImpl("matrix", List.of(grant));
    }

    @TestOnly
    void setUser(InternalUserImpl user) {
        authenticatedUser = Objects.requireNonNull(user, "user");
    }

    private void startAllowAllTransport() throws Exception {
        DefaultGitNativeRepositoryService repositories = new DefaultGitNativeRepositoryService(provider);
        if (transport == HTTP) {
            http = new Server();
            ServerConnector connector = new ServerConnector(http);
            connector.setHost("127.0.0.1");
            connector.setPort(0);
            http.addConnector(connector);
            OrionGitRoute route = new OrionGitRoute(
                    repositories, new GitTransportConfig(), provider, null);
            OrionHttpRouteServlet servlet =
                    new OrionHttpRouteServlet(
                            new OrionHttpRouteRegistry(Set.of(route)),
                            new OrionHttpResponseWriter(
                                    new ObjectMapper())) {
                        @Override
                        public void service(HttpServletRequest request,
                                            HttpServletResponse response)
                                throws IOException, ServletException {
                            request.setAttribute(
                                    OrionAuthorizationFilter.SECURITY_CONTEXT_ATTRIBUTE,
                                    SecurityContext.createContext().withUserIdentity(authenticatedUser));
                            super.service(request, response);
                        }
                    };
            ServletContextHandler context =
                    new ServletContextHandler();
            context.setContextPath("/");
            context.addServlet(new ServletHolder(servlet), "/*");
            http.setHandler(context);
            http.start();
            boundPort = connector.getLocalPort();
        } else {
            ssh = SshServer.setUpDefaultServer();
            ssh.setHost("127.0.0.1");
            ssh.setPort(0);
            ssh.setKeyPairProvider(KeyPairProvider.wrap(SSH_HOST_KEY));
            ssh.setUserAuthFactories(List.of(new UserAuthNoneFactory()));
            ssh.addSessionListener(new SessionListener() {
                @Override
                public void sessionCreated(Session session) {
                    session.setAttribute(GitSshTransportService.SSH_AUTHENTICATED_USER,
                            authenticatedUser);
                }
            });
            executor = new OrionExecutor(4, new OrionThreadFactory());
            ssh.setCommandFactory(new SshCommandFactory(
                    executor, null, null, repositories, new GitTransportConfig(), null, null, null));
            ssh.start();
            boundPort = ssh.getPort();
        }
    }

    private NativeGitRepository repository(GitRemoteRepository remote) {
        String path = URI.create(remote.uri()).getPath();
        String name = path == null || !path.startsWith("/") ? "" : path.substring(transport == HTTP ? 3 : 1);
        return success(provider.find(RepositoryName.fromGitPath(name).value()), "find " + name);
    }

    private GitRemoteRepository remoteRepository(String repositoryName) {
        return new GitRemoteRepository(
                storageRoot,
                transport.name().toLowerCase(Locale.ROOT) + "://" + (transport == SSH ? "matrix@" : "")
                        + "127.0.0.1:" + boundPort + (transport == HTTP ? "/r/" : "/") + repositoryName);
    }

    private static NativeGitRepository success(Result<NativeGitRepository> result, String operation) {
        if (result instanceof Result.Success<NativeGitRepository> success) {
            return success.value();
        }
        Result.Failure<NativeGitRepository> failure = (Result.Failure<NativeGitRepository>) result;
        throw new IllegalStateException(
                "Cannot " + operation + ": " + failure.message(),
                failure.throwable());
    }

    private static void requireRepositoryName(String repositoryName) {
        Objects.requireNonNull(repositoryName, "repositoryName");
        if (repositoryName.isBlank()
                || ".".equals(repositoryName)
                || "..".equals(repositoryName)
                || repositoryName.contains("/")
                || repositoryName.contains("\\")) {
            throw new IllegalArgumentException("Repository name must be one path segment: " + repositoryName);
        }
    }

    private static void deleteRecursively(Path directory) throws IOException {
        deleteRecursively(directory, Files::deleteIfExists);
    }

    @TestOnly
    static void deleteRecursively(Path directory, PathDeletion deletion) throws IOException {
        IOException[] failure = new IOException[1];
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    delete(file, deletion, failure);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException error) {
                    record(error, failure);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path path, IOException error) {
                    if (error != null) {
                        record(error, failure);
                    }
                    delete(path, deletion, failure);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (NoSuchFileException ignored) {
            // Temporary JGit metadata may disappear while its observer directory is being cleaned.
        }
        if (failure[0] != null) {
            throw failure[0];
        }
    }

    private static void delete(Path path, PathDeletion deletion, IOException[] failure) {
        try {
            deletion.delete(path);
        } catch (IOException error) {
            record(error, failure);
        }
    }

    private static void record(IOException error, IOException[] failure) {
        if (error instanceof NoSuchFileException) {
            return;
        }
        if (failure[0] == null) {
            failure[0] = error;
        } else if (failure[0] != error) {
            failure[0].addSuppressed(error);
        }
    }

    @FunctionalInterface
    interface PathDeletion {
        void delete(Path path) throws IOException;
    }
}
