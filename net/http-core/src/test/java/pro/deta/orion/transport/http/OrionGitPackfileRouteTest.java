package pro.deta.orion.transport.http;

import pro.deta.orion.git.nativestorage.GitStorage;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.schema.orion.v2.GrantAddress;
import pro.deta.orion.schema.orion.v2.GrantId;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.RoleId;
import pro.deta.orion.schema.orion.v2.ScopedGrant;
import pro.deta.orion.schema.orion.v2.ScopedRole;
import pro.deta.orion.schema.orion.v2.TeamId;
import pro.deta.orion.bootstrap.config.GitTransportConfig;
import pro.deta.orion.transport.git.DefaultGitNativeRepositoryService;
import pro.deta.orion.util.Result;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class OrionGitPackfileRouteTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime events =
            new pro.deta.orion.test.util.OrionTestRuntime();


    @TempDir
    private Path tempDir;

    @Test
    void rejectsKnownPackBeforeStorageReadForBranchRestrictedReader() throws Exception {
        GitProjectConfiguration backend = GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, events.events()), "team/project");
        NativeGitRepository repository = backend.create("team/project").valueOrFailure("repository");
        PublishedPackFixture pack = publishPack(repository);
        RecordingProvider provider = new RecordingProvider(backend);
        Grant restricted = new Grant("main-reader", List.of(
                new GrantExpression(GrantKey.REPOSITORY, "team/project"),
                new GrantExpression(GrantKey.BRANCH, "main")));
        SecurityContext reader = SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl("reader", List.of(restricted)));
        ResponseRecorder response = new ResponseRecorder();

        service(gitRoute(provider), request("GET",
                "/r/team/project.git/objects/pack/" + pack.packId().toHex() + ".pack", reader),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(response.body.size()).isZero();
        assertThat(provider.readCalls).isZero();
    }

    @Test
    void wildcardBranchReaderCanDownloadStoredPack() throws Exception {
        GitProjectConfiguration provider = GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, events.events()), "team/project");
        NativeGitRepository repository = provider.create("team/project").valueOrFailure("repository");
        PublishedPackFixture pack = publishPack(repository);
        Grant wildcard = new Grant("reader", List.of(
                new GrantExpression(GrantKey.REPOSITORY, "team/project"),
                new GrantExpression(GrantKey.BRANCH, "*")));
        SecurityContext reader = SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl("reader", List.of(wildcard)));
        ResponseRecorder response = new ResponseRecorder();

        service(gitRoute(provider), request("GET",
                "/r/team/project.git/objects/pack/" + pack.packId().toHex() + ".pack", reader),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.body.toByteArray()).isEqualTo(pack.packBytes());
    }

    @Test
    void assignedBranchDenyRevokesStoredPackAccessForExistingOrganizationIdentity() throws Exception {
        GitProjectConfiguration backend = GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, events.events()), "acme/team/project");
        NativeGitRepository repository = backend.create("acme/team/project").valueOrFailure("repository");
        PublishedPackFixture pack = publishPack(repository);
        RecordingProvider provider = new RecordingProvider(backend);
        AtomicReference<OrionDocument> current = new AtomicReference<>(organizationDocument(false));
        SecurityContext reader = SecurityContext.createContext().withUserIdentity(
                new InternalUserImpl("reader", new OrganizationId("acme"), current::get));
        OrionGitRoute route = gitRoute(provider);
        String path = "/r/acme/team/project.git/objects/pack/" + pack.packId().toHex() + ".pack";
        ResponseRecorder allowed = new ResponseRecorder();
        service(route, request("GET", path, reader), allowed.proxy());
        assertThat(allowed.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(allowed.body.toByteArray()).isEqualTo(pack.packBytes());

        current.set(organizationDocument(true));
        ResponseRecorder denied = new ResponseRecorder();
        service(route, request("GET", path, reader), denied.proxy());

        assertThat(denied.status).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(denied.body.size()).isZero();
        assertThat(provider.readCalls).isEqualTo(1);
    }

    @Test
    void hidesInternalPackEvenFromReaderWithRepositoryGrant() throws Exception {
        GitProjectConfiguration backend = GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, events.events()), "team/project");
        NativeGitRepository repository = backend.create("team/project").valueOrFailure("repository");
        PublishedPackFixture pack = publishPack(repository);
        RecordingProvider provider = new RecordingProvider(backend);
        provider.publicName = false;
        ResponseRecorder response = new ResponseRecorder();

        service(gitRoute(provider), request("GET",
                "/r/team/project.git/objects/pack/" + pack.packId().toHex() + ".pack",
                repositorySecurityContext("team/project")), response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_NOT_FOUND);
        assertThat(response.body.size()).isZero();
        assertThat(provider.readCalls).isZero();
    }

    @Test
    void usesTheSameCanonicalNameForAuthorizationAndProviderRead() throws Exception {
        GitProjectConfiguration backend =
                GitProjectConfiguration.forTests(GitStorage.file(tempDir, events.events()), "team/project");
        NativeGitRepository repository = backend.create("team/project")
                .valueOrFailure("repository");
        RecordingProvider provider = new RecordingProvider(backend);
        PublishedPackFixture pack = publishPack(repository);
        OrionGitRoute route = gitRoute(provider);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "GET",
                        "/r/team%2Fproject.git/objects/pack/"
                                + pack.packId().toHex()
                                + ".pack",
                        repositorySecurityContext("team/project")),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.contentType)
                .isEqualTo(OrionGitPackfileHandler.PACK_CONTENT_TYPE);
        assertThat(response.headers).containsEntry("Cache-Control", "no-cache");
        assertThat(response.contentLength).isEqualTo(pack.packBytes().length);
        assertThat(response.body.toByteArray()).isEqualTo(pack.packBytes());
        assertThat(provider.readCalls).isEqualTo(1);
        assertThat(provider.lastReadName).isEqualTo("team/project");
    }

    @Test
    void rejectsInvalidPackIdentifier() throws Exception {
        OrionGitRoute route = gitRoute(
                GitProjectConfiguration.forTests(GitStorage.file(tempDir, events.events()), "team/project"));
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "GET",
                        "/r/team/project.git/objects/pack/not-hex.pack",
                        repositorySecurityContext("team/project")),
                response.proxy());

        assertThat(response.status)
                .isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
    }

    @Test
    void returnsNotFoundForMissingPack() throws Exception {
        GitProjectConfiguration provider =
                GitProjectConfiguration.forTests(GitStorage.file(tempDir, events.events()), "team/project");
        provider.create("team/project").valueOrFailure("repository");
        OrionGitRoute route = gitRoute(provider);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "GET",
                        "/r/team/project.git/objects/pack/"
                                + "a".repeat(40)
                                + ".pack",
                        repositorySecurityContext("team/project")),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_NOT_FOUND);
    }

    @Test
    void rejectsReaderWithoutRepositoryGrant() throws Exception {
        GitProjectConfiguration provider =
                GitProjectConfiguration.forTests(GitStorage.file(tempDir, events.events()), "team/project");
        NativeGitRepository repository = provider.create("team/project")
                .valueOrFailure("repository");
        PublishedPackFixture pack = publishPack(repository);
        OrionGitRoute route = gitRoute(provider);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "GET",
                        "/r/team/project.git/objects/pack/"
                                + pack.packId().toHex()
                                + ".pack",
                        authenticatedContext()),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
    }

    @Test
    void rejectsInvalidRepositoryNamesBeforeProviderRead() throws Exception {
        RecordingProvider provider = new RecordingProvider(
                GitProjectConfiguration.forTests(GitStorage.file(tempDir, events.events()), "team/project"));
        OrionGitRoute route = gitRoute(provider);
        String packId = "a".repeat(40);

        for (String repositoryPath : List.of(
                "team/../project.git", "Repo.git", "repo%GG.git", "//repo.git")) {
            ResponseRecorder response = new ResponseRecorder();

            service(route,
                    request(
                            "GET",
                            "/r/" + repositoryPath + "/objects/pack/" + packId + ".pack",
                            repositorySecurityContext("repo")),
                    response.proxy());

            assertThat(response.status)
                    .as("repository path %s", repositoryPath)
                    .isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
        }

        assertThat(provider.readCalls).isZero();
        assertThat(provider.lastReadName).isNull();
    }

    private static OrionGitRoute gitRoute(GitProjectConfiguration provider) {
        return new OrionGitRoute(new DefaultGitNativeRepositoryService(provider), new GitTransportConfig(), provider, null);
    }

    private static OrionDocument organizationDocument(boolean denySecret) {
        ScopedGrant allow = new ScopedGrant(new GrantId("read"), ScopedGrant.Effect.ALLOW,
                List.of(new GrantExpression(GrantKey.READ, "true"), new GrantExpression(GrantKey.BRANCH, "*")));
        ScopedGrant deny = new ScopedGrant(new GrantId("deny"), ScopedGrant.Effect.DENY,
                List.of(new GrantExpression(GrantKey.READ, "true"),
                        new GrantExpression(GrantKey.BRANCH, "secret")));
        ScopedRole role = new ScopedRole(new RoleId("reader"), List.of(), denySecret
                ? List.of(GrantAddress.parse("acme/read"), GrantAddress.parse("acme/deny"))
                : List.of(GrantAddress.parse("acme/read")));
        User user = new User("reader", null, null, null, List.of(), List.of("acme/reader"), List.of());
        OrionDocument.Repository repository = new OrionDocument.Repository("project", "",
                OrionDocument.Repository.DEFAULT_BRANCH,
                List.of(), List.of(), List.of(), List.of(), Optional.empty());
        OrionDocument.Team team = new OrionDocument.Team(new TeamId("team"), "", List.of(), List.of(),
                List.of(repository));
        OrionDocument.Organization organization = new OrionDocument.Organization(new OrganizationId("acme"), "",
                List.of(user), List.of(allow, deny), List.of(role), List.of(team),
                List.of(), List.of(), List.of(), List.of());
        return new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl()),
                List.of(organization));
    }

    private static PublishedPackFixture publishPack(
            NativeGitRepository repository) throws IOException {
        byte[] data = "published".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(bytes), 1);
             BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(data))) {
            writer.writeObject(GitObjectType.BLOB, data.length, input);
            writer.finish();
        }
        byte[] packBytes = bytes.toByteArray();
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(packBytes))) {
            return new PublishedPackFixture(repository.ingestAndPublish(input).packChecksum(), packBytes);
        }
    }

    private static void service(
            OrionHttpRoute route,
            HttpServletRequest request,
            HttpServletResponse response) throws Exception {
        OrionHttpRouteServlet servlet = new OrionHttpRouteServlet(
                new OrionHttpRouteRegistry(Set.of(route)),
                new OrionHttpResponseWriter(new ObjectMapper()));
        servlet.service(request, response);
    }

    private static HttpServletRequest request(
            String method,
            String pathInfo,
            SecurityContext securityContext) {
        return stub(HttpServletRequest.class, (proxy, invokedMethod, args) ->
                switch (invokedMethod.getName()) {
                    case "getMethod" -> method;
                    case "getPathInfo" -> pathInfo;
                    case "getAttribute" -> {
                        if (OrionAuthorizationFilter
                                .SECURITY_CONTEXT_ATTRIBUTE
                                .equals(args[0])) {
                            yield securityContext;
                        }
                        yield null;
                    }
                    case "toString" ->
                            "HttpServletRequest[pathInfo=" + pathInfo + "]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(
                            invokedMethod.toString());
                });
    }

    private static SecurityContext repositorySecurityContext(
            String repositoryName) {
        Grant grant = new Grant("repository", List.of(
                new GrantExpression(GrantKey.REPOSITORY, repositoryName)));
        return SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl(
                        "git-user",
                        List.of(grant)));
    }

    private static SecurityContext authenticatedContext() {
        return SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl("git-user", List.of()));
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                handler));
    }

    private record PublishedPackFixture(
            PackChecksum packId,
            byte[] packBytes) {
        private PublishedPackFixture {
            packBytes = packBytes.clone();
        }

        @Override
        public byte[] packBytes() {
            return packBytes.clone();
        }
    }

    private final class RecordingProvider extends GitProjectConfiguration {
        @Override
        public void close() {
            backend.close();
        }

        private final GitProjectConfiguration backend;
        private int readCalls;
        private String lastReadName;
        private boolean publicName = true;

        @Override
        public boolean isPublicRepositoryName(String repositoryName) {
            return publicName;
        }

        private RecordingProvider(GitProjectConfiguration backend) {
            super(GitStorage.inMemory(events.events()));
            this.backend = backend;
        }

        @Override
        public List<String> registeredNames() {
            return backend.registeredNames();
        }

        @Override
        public boolean exists(String repositoryName) {
            return backend.exists(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> create(String repositoryName) {
            return backend.create(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> find(String repositoryName) {
            readCalls++;
            lastReadName = repositoryName;
            return backend.find(repositoryName);
        }
    }

    private static final class ResponseRecorder {
        private int status;
        private String contentType;
        private long contentLength;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        private HttpServletResponse proxy() {
            return stub(HttpServletResponse.class, (proxy, method, args) ->
                    switch (method.getName()) {
                        case "setStatus" -> {
                            status = (int) args[0];
                            yield null;
                        }
                        case "sendError" -> {
                            status = (int) args[0];
                            yield null;
                        }
                        case "setHeader" -> {
                            headers.put((String) args[0], (String) args[1]);
                            yield null;
                        }
                        case "setContentType" -> {
                            contentType = (String) args[0];
                            yield null;
                        }
                        case "setContentLengthLong" -> {
                            contentLength = (long) args[0];
                            yield null;
                        }
                        case "getOutputStream" ->
                                new ByteArrayServletOutputStream(body);
                        case "toString" -> "HttpServletResponseRecorder";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(
                                method.toString());
                    });
        }
    }

    private static final class ByteArrayServletOutputStream
            extends ServletOutputStream {
        private final ByteArrayOutputStream output;

        private ByteArrayServletOutputStream(
                ByteArrayOutputStream output) {
            this.output = output;
        }

        @Override
        public void write(int value) throws IOException {
            output.write(value);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
        }
    }
}
