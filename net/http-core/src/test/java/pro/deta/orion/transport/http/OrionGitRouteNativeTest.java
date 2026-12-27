package pro.deta.orion.transport.http;

import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.git.s3.GitProjectConfiguration;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.git.parser.v2.pkt.GitPktLine;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.TeamId;
import pro.deta.orion.bootstrap.config.GitTransportConfig;
import pro.deta.orion.transport.git.DefaultGitNativeRepositoryService;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionGitRouteNativeTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String REPOSITORY_NAME = "team/project";
    private static final String NULL_ID = "0".repeat(40);

    @TempDir
    private Path tempDir;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void organizationLocalCreationAllowsPushAndReadThroughBothEntryPoints(boolean apiCreation) throws Exception {
        GitProjectConfiguration provider = GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, testRuntime.events()), "acme/team/new");
        Grant access = new Grant("access", List.of(new GrantExpression(GrantKey.REPOSITORY, "acme/team/new"),
                new GrantExpression(GrantKey.CREATE, "true"), new GrantExpression(GrantKey.READ_WRITE, "true")));
        User alice = new User("alice", null, null, null, List.of(), List.of(), List.of(access));
        OrganizationId organization = new OrganizationId("acme");
        OrionDocument.Team team = new OrionDocument.Team(new TeamId("team"), "", List.of(), List.of(), List.of());
        OrionDocument.Organization org = new OrionDocument.Organization(organization, "", List.of(alice),
                List.of(), List.of(), List.of(team), List.of(), List.of(), List.of(), List.of());
        StorageManagementFixture.State fixture = StorageManagementFixture.open(testRuntime, provider, List.of(org),
                new pro.deta.orion.keymaterial.OrionKeyMaterial());
        SecurityContext actor = SecurityContext.createContext().withUserIdentity(new InternalUserImpl("alice",
                organization, () -> fixture.desired().editor().current().result().valueOrFailure("configuration")));
        if (apiCreation) {
            OrionAdminCreateRepositoryRoute creation = new OrionAdminCreateRepositoryRoute(provider,
                    fixture.management(), new ObjectMapper());
            assertThat(creation.doPost(StorageManagementFixture.request("{\"name\":\"acme/team/new\"}",
                    actor, "acme")).status()).isEqualTo(HttpServletResponse.SC_CREATED);
        }
        OrionGitRoute route = new OrionGitRoute(new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, fixture.management());
        byte[] data = "first-push".getBytes(StandardCharsets.UTF_8);
        ObjectId object = blobId(data);
        ResponseRecorder pushed = new ResponseRecorder();
        service(route, request("POST", "/r/acme/team/new.git/git-receive-pack",
                "application/x-git-receive-pack-request", null, Map.of(), receiveRequest(object, pack(object, data)),
                actor), pushed.proxy());
        assertThat(pushed.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(pushed.body()).contains("ok refs/heads/main\n");
        ResponseRecorder read = new ResponseRecorder();
        service(route, request("GET", "/r/acme/team/new.git/info/refs", null, "git-upload-pack",
                Map.of(), new byte[0], actor), read.proxy());
        assertThat(read.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(read.body()).contains(object.toHex() + " refs/heads/main");
        ResponseRecorder denied = new ResponseRecorder();
        service(route, request("GET", "/r/acme/team/sibling.git/info/refs", null, "git-upload-pack",
                Map.of(), new byte[0], actor), denied.proxy());
        assertThat(denied.status).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(fixture.desired().editor().current().result().valueOrFailure("configuration")
                .organizations().getFirst().teams().getFirst().repositories())
                .extracting(OrionDocument.Repository::id).containsExactly("new");
    }

    @Test
    void protocolV2DiscoveryOmitsServiceAnnouncement() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "GET",
                        "/r/team%2Fproject.git/info/refs",
                        null,
                        "git-upload-pack",
                        Map.of(
                                "Host", "git.example",
                                "Git-Protocol", "version=2"),
                        new byte[0],
                        repositorySecurityContext()),
                response.proxy());

        String body = response.body();
        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.contentType)
                .isEqualTo("application/x-git-upload-pack-advertisement");
        assertNoCacheHeaders(response);
        assertThat(body)
                .doesNotContain("# service=git-upload-pack")
                .startsWith("000eversion 2\n")
                .contains("version 2\n")
                .contains("fetch=")
                .contains("ref-in-want")
                .contains("packfile-uris")
                .contains("sideband-all");
    }

    @Test
    void branchRestrictedDiscoveryDoesNotAdvertisePackfileUris() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route, request("GET", "/r/team/project.git/info/refs", null, "git-upload-pack",
                Map.of("Git-Protocol", "version=2"), new byte[0], branchRestrictedContext()), response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.body()).contains("fetch=", "ref-in-want").doesNotContain("packfile-uris");
    }

    @Test
    void branchRestrictedHttpDiscoveryAndLsRefsHideSecretBranchesAndAllTags() throws Exception {
        GitProjectConfiguration provider = provider();
        PublishedObjectFixture fixture = publishObject(provider);
        NativeGitRepository repository = provider.find(REPOSITORY_NAME).valueOrFailure("repository");
        ObjectId secret = repository.writeObject(GitObjectType.BLOB, "secret".getBytes(StandardCharsets.UTF_8));
        repository.updateRef(RefUpdate.fromWire("refs/heads/secret", NULL_ID, secret.toHex()));
        repository.updateRef(
                RefUpdate.fromWire("refs/tags/readable-target", NULL_ID, fixture.objectId().toHex()));
        ObjectId tag = repository.writeObject(GitObjectType.TAG,
                ("object " + secret + "\ntype blob\ntag private\n\nprivate tag\n")
                        .getBytes(StandardCharsets.UTF_8));
        repository.updateRef(RefUpdate.fromWire("refs/tags/private", NULL_ID, tag.toHex()));
        OrionGitRoute route = new OrionGitRoute(new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder legacy = new ResponseRecorder();

        service(route, request("GET", "/r/team/project.git/info/refs", null, "git-upload-pack",
                Map.of(), new byte[0], branchRestrictedContext()), legacy.proxy());

        assertThat(legacy.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(legacy.body()).contains(fixture.objectId() + " refs/heads/main")
                .doesNotContain("refs/heads/secret", "refs/tags/", secret.toHex(), tag.toHex());
        ByteArrayOutputStream command = new ByteArrayOutputStream();
        writePacket(command, "command=ls-refs\n");
        command.writeBytes("0001".getBytes(StandardCharsets.US_ASCII));
        writePacket(command, "symrefs\n");
        writePacket(command, "peel\n");
        command.writeBytes("0000".getBytes(StandardCharsets.US_ASCII));
        ResponseRecorder v2 = new ResponseRecorder();

        service(route, request("POST", "/r/team/project.git/git-upload-pack",
                "application/x-git-upload-pack-request", null, Map.of("Git-Protocol", "version=2"),
                command.toByteArray(), branchRestrictedContext()), v2.proxy());

        assertThat(v2.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(v2.body()).contains(fixture.objectId() + " refs/heads/main",
                "HEAD symref-target:refs/heads/main")
                .doesNotContain("refs/heads/secret", "refs/tags/", secret.toHex(), tag.toHex(), "peeled:");
    }

    @Test
    void branchRestrictedFetchRejectsUnadvertisedPackfileUris() throws Exception {
        GitProjectConfiguration provider = provider();
        PublishedObjectFixture fixture = publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        assertThatThrownBy(() -> service(route, request("POST", "/r/team/project.git/git-upload-pack",
                "application/x-git-upload-pack-request", null, Map.of("Git-Protocol", "version=2"),
                fetchRequest(fixture.objectId()), branchRestrictedContext()), response.proxy()))
                .isInstanceOf(IOException.class)
                .hasMessage("Fetch capability was not advertised: packfile-uris");

        assertThat(response.body()).doesNotContain("packfile-uris\n", "https://", "PACK");
    }

    @Test
    void branchRestrictedFetchStillReturnsAnInlinePack() throws Exception {
        GitProjectConfiguration provider = provider();
        PublishedObjectFixture fixture = publishObject(provider);
        NativeGitRepository repository = provider.find(REPOSITORY_NAME).valueOrFailure("repository");
        ObjectId secret = repository.writeObject(GitObjectType.BLOB, "secret".getBytes(StandardCharsets.UTF_8));
        repository.updateRef(RefUpdate.fromWire("refs/heads/secret", NULL_ID, secret.toHex()));
        OrionGitRoute route = new OrionGitRoute(new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writePacket(body, "command=fetch\n");
        body.writeBytes("0001".getBytes(StandardCharsets.US_ASCII));
        writePacket(body, "want " + fixture.objectId().toHex() + "\n");
        writePacket(body, "done\n");
        body.writeBytes("0000".getBytes(StandardCharsets.US_ASCII));
        ResponseRecorder response = new ResponseRecorder();

        service(route, request("POST", "/r/team/project.git/git-upload-pack",
                "application/x-git-upload-pack-request", null, Map.of("Git-Protocol", "version=2"),
                body.toByteArray(), branchRestrictedContext()), response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.body()).contains("packfile\n", "PACK").doesNotContain("packfile-uris\n");
        ByteArrayOutputStream packBytes = new ByteArrayOutputStream();
        try (BufferedByteInputV2 input = new BufferedByteInputV2(
                new ByteArrayInputStream(response.body.toByteArray()))) {
            boolean packStarted = false;
            GitPktLine packet;
            while ((packet = GitPktLine.readNextFrom(input).orElseThrow()) != GitPktLine.Control.FLUSH) {
                if (packet instanceof GitPktLine.Data data) {
                    if (packStarted) {
                        assertThat(data.content()[0]).isEqualTo((byte) 1);
                        packBytes.write(data.content(), 1, data.content().length - 1);
                    } else if (data.text().equals("packfile")) {
                        packStarted = true;
                    }
                }
            }
        }
        NativeGitRepository downloaded = NativeGitRepository.createInMemory(
                RepositoryName.parse("downloaded"), testRuntime.events());
        testRuntime.own(downloaded);
        try (BufferedByteInputV2 input = new BufferedByteInputV2(
                new ByteArrayInputStream(packBytes.toByteArray()))) {
            PackMetadata received = downloaded.ingestAndPublish(input);
            List<IndexedObject> objects = downloaded.index().withAccess(
                    access -> access.objects(received.packId()));
            assertThat(objects).extracting(IndexedObject::objectId)
                    .containsExactly(fixture.objectId()).doesNotContain(secret);
        }
    }

    @Test
    void postUsesAutoPackfileUriBaseFromSmartHttpRequest() throws Exception {
        GitProjectConfiguration provider = provider();
        PublishedObjectFixture fixture = publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "POST",
                        "/r/team/project.git/git-upload-pack",
                        "application/x-git-upload-pack-request",
                        null,
                        Map.of(
                                "Host", "git.example",
                                "Git-Protocol", "version=2"),
                        fetchRequest(fixture.objectId()),
                        repositorySecurityContext()),
                response.proxy());

        String body = response.body();
        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.contentType)
                .isEqualTo("application/x-git-upload-pack-result");
        assertNoCacheHeaders(response);
        assertThat(body)
                .contains("packfile-uris\n")
                .contains(fixture.packId().toHex()
                        + " https://git.example/r/team/project.git/objects/pack/"
                        + fixture.packId().toHex()
                        + ".pack\n");
        String advertisedUri = body.substring(body.indexOf("https://git.example/r/")).split("\n", 2)[0];
        ResponseRecorder download = new ResponseRecorder();
        service(route, request("GET", java.net.URI.create(advertisedUri).getRawPath(), null, null,
                Map.of(), new byte[0], repositorySecurityContext()), download.proxy());
        assertThat(download.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(download.contentType).isEqualTo(OrionGitPackfileHandler.PACK_CONTENT_TYPE);
        assertThat(download.body.toByteArray()).startsWith("PACK".getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    void postDecodesGzipRequestBody() throws Exception {
        GitProjectConfiguration provider = provider();
        PublishedObjectFixture fixture = publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "POST",
                        "/r/team/project.git/git-upload-pack",
                        "application/x-git-upload-pack-request",
                        null,
                        Map.of(
                                "Content-Encoding", "gzip",
                                "Git-Protocol", "version=2"),
                        gzip(fetchRequest(fixture.objectId())),
                        repositorySecurityContext()),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.contentType)
                .isEqualTo("application/x-git-upload-pack-result");
        assertNoCacheHeaders(response);
        assertThat(response.body()).contains("packfile-uris\n");
    }

    @Test
    void postDecodesGzipReceivePackRequestBody() throws Exception {
        GitProjectConfiguration provider = provider();
        NativeGitRepository repository = provider.create(REPOSITORY_NAME)
                .valueOrFailure("repository");
        byte[] data = "received".getBytes(StandardCharsets.UTF_8);
        ObjectId objectId = blobId(data);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "POST",
                        "/r/team/project.git/git-receive-pack",
                        "application/x-git-receive-pack-request",
                        null,
                        Map.of("Content-Encoding", "gzip"),
                        gzip(receiveRequest(objectId, pack(objectId, data))),
                        repositoryWriteSecurityContext()),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.contentType)
                .isEqualTo("application/x-git-receive-pack-result");
        assertNoCacheHeaders(response);
        assertThat(response.body())
                .contains("unpack ok\n")
                .contains("ok refs/heads/main\n");
        assertThat(repository.refs())
                .containsEntry("refs/heads/main", objectId.toHex());
    }

    @Test
    void postRejectsUnsupportedContentEncoding() throws Exception {
        GitProjectConfiguration provider = provider();
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "POST",
                        "/r/team/project.git/git-upload-pack",
                        "application/x-git-upload-pack-request",
                        null,
                        Map.of("Content-Encoding", "br"),
                        new byte[0],
                        repositorySecurityContext()),
                response.proxy());

        assertThat(response.status)
                .isEqualTo(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
        assertNoCacheHeaders(response);
    }

    @Test
    void postRejectsMalformedGzipRequestBody() throws Exception {
        GitProjectConfiguration provider = provider();
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "POST",
                        "/r/team/project.git/git-upload-pack",
                        "application/x-git-upload-pack-request",
                        null,
                        Map.of("Content-Encoding", "gzip"),
                        new byte[]{0x1f, (byte) 0x8b},
                        repositorySecurityContext()),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
        assertNoCacheHeaders(response);
    }

    @Test
    void postRejectsUnexpectedContentTypeBeforeReadingRepository()
            throws Exception {
        GitProjectConfiguration provider = provider();
        provider.create(REPOSITORY_NAME).valueOrFailure("repository");
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "POST",
                        "/r/team/project.git/git-upload-pack",
                        "application/octet-stream",
                        null,
                        Map.of(
                                "Host", "git.example",
                                "Git-Protocol", "version=2"),
                        fetchRequest(new ObjectId("1".repeat(40))),
                        repositorySecurityContext()),
                response.proxy());

        assertThat(response.status)
                .isEqualTo(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
        assertNoCacheHeaders(response);
    }

    @Test
    void postRequiresCanonicalExactContentType() throws Exception {
        GitProjectConfiguration provider = provider();
        provider.create(REPOSITORY_NAME).valueOrFailure("repository");
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);

        for (String contentType : List.of(
                "application/x-git-upload-pack-request; charset=UTF-8",
                "Application/X-Git-Upload-Pack-Request")) {
            ResponseRecorder response = new ResponseRecorder();

            service(route,
                    request(
                            "POST",
                            "/r/team/project.git/git-upload-pack",
                            contentType,
                            null,
                            Map.of("Host", "git.example"),
                            new byte[0],
                            repositorySecurityContext()),
                    response.proxy());

            assertThat(response.status)
                    .isEqualTo(HttpServletResponse.SC_UNSUPPORTED_MEDIA_TYPE);
            assertNoCacheHeaders(response);
        }
    }

    @Test
    void headUsesSmartDiscoveryGetSemantics() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();

        service(route,
                request(
                        "HEAD",
                        "/r/team/project.git/info/refs",
                        null,
                        "git-upload-pack",
                        Map.of("Host", "git.example"),
                        new byte[0],
                        repositorySecurityContext()),
                response.proxy());

        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.contentType)
                .isEqualTo("application/x-git-upload-pack-advertisement");
        assertNoCacheHeaders(response);
        assertThat(response.body()).isEmpty();
    }

    @Test
    void rejectsUnknownDiscoveryServiceAsForbidden() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        for (String method : List.of("GET", "HEAD")) {
            ResponseRecorder response = new ResponseRecorder();
            service(route, request(method, "/r/team/project.git/info/refs", null, "git-unknown",
                    Map.of(), new byte[0], repositorySecurityContext()), response.proxy());
            assertThat(response.status).as(method).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
            assertThat(response.body()).isEmpty();
        }
    }

    @Test
    void rejectsMissingOrBlankDiscoveryServiceAsBadRequest() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        for (String method : List.of("GET", "HEAD")) {
            for (String service : new String[]{null, "", " "}) {
                ResponseRecorder response = new ResponseRecorder();
                service(route, request(method, "/r/team/project.git/info/refs", null, service,
                        Map.of(), new byte[0], repositorySecurityContext()), response.proxy());
                assertThat(response.status).as("%s service=%s", method, service)
                        .isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
                assertThat(response.body()).isEmpty();
            }
        }
    }

    @Test
    void rejectsEndpointSpecificWrongMethodsWithAccurateAllowHeader()
            throws Exception {
        GitProjectConfiguration provider = provider();
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider),
                autoPackfileUriConfig(), provider, null);
        ResponseRecorder getRpcResponse = new ResponseRecorder();
        ResponseRecorder postDiscoveryResponse = new ResponseRecorder();

        service(route,
                request(
                        "GET",
                        "/r/team/project.git/git-upload-pack",
                        null,
                        null,
                        Map.of(),
                        new byte[0],
                        repositorySecurityContext()),
                getRpcResponse.proxy());
        service(route,
                request(
                        "POST",
                        "/r/team/project.git/info/refs",
                        null,
                        "git-upload-pack",
                        Map.of(),
                        new byte[0],
                        repositorySecurityContext()),
                postDiscoveryResponse.proxy());

        assertThat(getRpcResponse.status)
                .isEqualTo(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
        assertThat(getRpcResponse.headers).containsEntry("Allow", "POST");
        assertNoCacheHeaders(getRpcResponse);
        assertThat(postDiscoveryResponse.status)
                .isEqualTo(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
        assertThat(postDiscoveryResponse.headers)
                .containsEntry("Allow", "GET, HEAD");
        assertNoCacheHeaders(postDiscoveryResponse);
    }

    @Test
    void requiresExplicitRepositoryBoundaryAndExactChildPath() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        for (String path : List.of("/r/team/project/info/refs", "/r/team/project/git-upload-pack")) {
            ResponseRecorder response = new ResponseRecorder();
            service(route, request("GET", path, null, "git-upload-pack", Map.of(),
                    new byte[0], repositorySecurityContext()), response.proxy());
            assertThat(response.status).as(path).isEqualTo(HttpServletResponse.SC_BAD_REQUEST);
            assertThat(response.body()).isEmpty();
        }
        for (String operation : List.of("extra/info/refs", "extra/git-upload-pack", "info/refs/extra")) {
            ResponseRecorder response = new ResponseRecorder();
            service(route, request("GET", "/r/team/project.git/" + operation, null, "git-upload-pack",
                    Map.of(), new byte[0], repositorySecurityContext()), response.proxy());
            assertThat(response.status).as(operation).isEqualTo(HttpServletResponse.SC_NOT_FOUND);
            assertThat(response.body()).isEmpty();
        }
    }

    @Test
    void repositorySegmentsMayHaveOperationNames() throws Exception {
        String name = "organization/team/info/refs/project";
        GitProjectConfiguration provider = GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, testRuntime.events()), name);
        provider.create(name).valueOrFailure("repository");
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        ResponseRecorder response = new ResponseRecorder();
        service(route, request("GET", "/r/" + name + ".git/info/refs", null, "git-upload-pack",
                Map.of("Git-Protocol", "version=2"), new byte[0], repositorySecurityContext(name)),
                response.proxy());
        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.body()).startsWith("000eversion 2\n");
    }

    @Test
    void rejectsDeniedReadAndWriteBeforeOpeningBodyOrResponseStream() throws Exception {
        GitProjectConfiguration provider = provider();
        provider.create(REPOSITORY_NAME).valueOrFailure("repository");
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        SecurityContext unrelated = repositorySecurityContext("other/repository");
        for (String operation : List.of("info/refs", "git-upload-pack", "git-receive-pack")) {
            HttpServletRequest original = request(operation.equals("info/refs") ? "GET" : "POST",
                    "/r/team/project.git/" + operation, "application/x-git-upload-pack-request",
                    "git-upload-pack", Map.of(), new byte[0],
                    operation.equals("git-receive-pack") ? repositorySecurityContext() : unrelated);
            HttpServletRequest guarded = stub(HttpServletRequest.class, (proxy, method, args) -> {
                assertThat(method.getName()).isNotEqualTo("getInputStream");
                return method.invoke(original, args);
            });
            ResponseRecorder response = new ResponseRecorder();
            service(route, guarded, response.proxy());
            assertThat(response.status).as(operation).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
            assertThat(response.contentType).isNull();
            assertThat(response.body()).isEmpty();
        }
    }

    @Test
    void receiveDiscoveryRequiresCreateGrantForMissingRepository() throws Exception {
        GitProjectConfiguration provider = provider();
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider,
                StorageManagementFixture.create(testRuntime, provider, List.of()));
        ResponseRecorder denied = new ResponseRecorder();
        service(route, request("GET", "/r/team/project.git/info/refs", null, "git-receive-pack",
                Map.of(), new byte[0], repositoryWriteSecurityContext()), denied.proxy());
        assertThat(denied.status).isEqualTo(HttpServletResponse.SC_FORBIDDEN);
        assertThat(provider.exists(REPOSITORY_NAME)).isFalse();
        Grant grant = new Grant("create", List.of(
                new GrantExpression(GrantKey.REPOSITORY, REPOSITORY_NAME),
                new GrantExpression(GrantKey.CREATE, "true")));
        SecurityContext creator = SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl("creator", List.of(grant)));
        ResponseRecorder allowed = new ResponseRecorder();
        service(route, request("GET", "/r/team/project.git/info/refs", null, "git-receive-pack",
                Map.of(), new byte[0], creator), allowed.proxy());
        assertThat(allowed.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(provider.exists(REPOSITORY_NAME)).isTrue();
    }

    @Test
    void unknownHttpVerbUsesChildAllowHeader() throws Exception {
        GitProjectConfiguration provider = provider();
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        for (String[] endpoint : new String[][]{
                {"info/refs", "GET, HEAD"}, {"git-upload-pack", "POST"},
                {"git-receive-pack", "POST"}, {"objects/pack/" + "a".repeat(40) + ".pack", "GET"}}) {
            ResponseRecorder response = new ResponseRecorder();
            service(route, request("OPTIONS", "/r/team/project.git/" + endpoint[0], null, null,
                    Map.of(), new byte[0], repositorySecurityContext()), response.proxy());
            assertThat(response.status).isEqualTo(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            assertThat(response.headers).containsEntry("Allow", endpoint[1]);
        }
    }

    @Test
    void usesOneContextRelativePathForRoutingAndRepositoryResolution() throws Exception {
        GitProjectConfiguration provider = provider();
        publishObject(provider);
        OrionGitRoute route = new OrionGitRoute(
                new DefaultGitNativeRepositoryService(provider), autoPackfileUriConfig(), provider, null);
        HttpServletRequest original = request("GET", "/r/team/project.git/info/refs", null, "git-upload-pack",
                Map.of("Git-Protocol", "version=2"), new byte[0], repositorySecurityContext());
        HttpServletRequest mounted = stub(HttpServletRequest.class, (proxy, method, args) ->
                switch (method.getName()) {
                    case "getPathInfo" -> null;
                    case "getContextPath" -> "/orion";
                    case "getRequestURI" -> "/orion/r/team/project.git/info/refs";
                    default -> method.invoke(original, args);
                });
        ResponseRecorder response = new ResponseRecorder();
        service(route, mounted, response.proxy());
        assertThat(response.status).isEqualTo(HttpServletResponse.SC_OK);
        assertThat(response.body()).startsWith("000eversion 2\n");
    }

    private static void assertNoCacheHeaders(ResponseRecorder response) {
        assertThat(response.headers)
                .containsEntry("Expires", "Fri, 01 Jan 1980 00:00:00 GMT")
                .containsEntry("Pragma", "no-cache")
                .containsEntry(
                        "Cache-Control",
                        "no-cache, max-age=0, must-revalidate");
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

    private GitProjectConfiguration provider() {
        return GitProjectConfiguration.forTests(
                GitStorage.file(tempDir, testRuntime.events()), REPOSITORY_NAME);
    }

    private static GitTransportConfig autoPackfileUriConfig() {
        GitTransportConfig config = new GitTransportConfig();
        config.getPackfileUri().setBaseUri("auto");
        return config;
    }

    private static PublishedObjectFixture publishObject(
            GitProjectConfiguration provider) throws IOException {
        NativeGitRepository repository = provider.create(REPOSITORY_NAME)
                .valueOrFailure("repository");
        byte[] data = "published".getBytes(StandardCharsets.UTF_8);
        ObjectId objectId = repository.writeObject(GitObjectType.BLOB, data);
        byte[] packBytes = pack(objectId, data);
        PackChecksum packId;
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(packBytes))) {
            packId = repository.ingestAndPublish(input).packChecksum();
        }
        repository.updateRef(RefUpdate.fromWire("refs/heads/main", NULL_ID, objectId.toHex()));
        return new PublishedObjectFixture(
                objectId,
                packId);
    }

    private static ObjectId blobId(byte[] data) {
        java.security.MessageDigest digest = GitHashAlgorithm.SHA1.newDigest();
        digest.update(("blob " + data.length + "\0").getBytes(StandardCharsets.US_ASCII));
        return new ObjectId(HexFormat.of().formatHex(digest.digest(data)));
    }

    private static byte[] pack(ObjectId objectId, byte[] data) throws IOException {
        assertThat(blobId(data)).isEqualTo(objectId);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(bytes), 1);
             BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(data))) {
            writer.writeObject(GitObjectType.BLOB, data.length, input);
            writer.finish();
        }
        return bytes.toByteArray();
    }

    private static byte[] fetchRequest(ObjectId objectId) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        writePacket(output, "command=fetch\n");
        output.writeBytes("0001".getBytes(StandardCharsets.US_ASCII));
        writePacket(output, "packfile-uris https\n");
        writePacket(output, "want " + objectId.toHex() + "\n");
        writePacket(output, "done\n");
        output.writeBytes("0000".getBytes(StandardCharsets.US_ASCII));
        return output.toByteArray();
    }

    private static byte[] gzip(byte[] body) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(body);
        }
        return output.toByteArray();
    }

    private static byte[] receiveRequest(ObjectId objectId, byte[] pack) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        writePacket(
                output,
                NULL_ID
                        + " "
                        + objectId.toHex()
                        + " refs/heads/main\0report-status\n");
        output.writeBytes("0000".getBytes(StandardCharsets.US_ASCII));
        output.writeBytes(pack);
        return output.toByteArray();
    }

    private static void writePacket(
            ByteArrayOutputStream output,
            String payload) {
        byte[] payloadBytes = payload.getBytes(StandardCharsets.US_ASCII);
        output.writeBytes("%04x".formatted(payloadBytes.length + 4)
                .getBytes(StandardCharsets.US_ASCII));
        output.writeBytes(payloadBytes);
    }

    private static HttpServletRequest request(
            String method,
            String pathInfo,
            String contentType,
            String service,
            Map<String, String> headers,
            byte[] body,
            SecurityContext securityContext) {
        return stub(HttpServletRequest.class, (proxy, invokedMethod, args) ->
                switch (invokedMethod.getName()) {
                    case "getMethod" -> method;
                    case "getPathInfo" -> pathInfo;
                    case "getRequestURI" -> pathInfo;
                    case "getContextPath" -> "";
                    case "getParameter" ->
                            "service".equals(args[0]) ? service : null;
                    case "getContentType" -> contentType;
                    case "getInputStream" ->
                            new ByteArrayServletInputStream(body);
                    case "getHeader" -> headers.get((String) args[0]);
                    case "isSecure" -> true;
                    case "getScheme" -> "http";
                    case "getServerName" -> "internal";
                    case "getServerPort" -> 8080;
                    case "getRemoteAddr" -> "127.0.0.1";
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

    private static SecurityContext repositorySecurityContext() {
        return repositorySecurityContext(REPOSITORY_NAME);
    }

    private static SecurityContext branchRestrictedContext() {
        Grant grant = new Grant("main-reader", List.of(
                new GrantExpression(GrantKey.REPOSITORY, REPOSITORY_NAME),
                new GrantExpression(GrantKey.BRANCH, "main")));
        return SecurityContext.createContext().withUserIdentity(new InternalUserImpl("reader", List.of(grant)));
    }

    private static SecurityContext repositorySecurityContext(String name) {
        Grant grant = new Grant("repository", List.of(
                new GrantExpression(GrantKey.REPOSITORY, name)));
        return SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl(
                        "git-user",
                        List.of(grant)));
    }

    private static SecurityContext repositoryWriteSecurityContext() {
        Grant grant = new Grant("repository", List.of(
                new GrantExpression(GrantKey.REPOSITORY, REPOSITORY_NAME),
                new GrantExpression(
                        GrantKey.READ_WRITE, "true")));
        return SecurityContext.createContext()
                .withUserIdentity(new InternalUserImpl(
                        "git-user",
                        List.of(grant)));
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                handler));
    }

    private record PublishedObjectFixture(
            ObjectId objectId,
            PackChecksum packId) {
    }

    private static final class ResponseRecorder {
        private int status;
        private String contentType;
        private final Map<String, String> headers = new LinkedHashMap<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        private HttpServletResponse proxy() {
            return stub(HttpServletResponse.class, (proxy, method, args) ->
                    switch (method.getName()) {
                        case "setStatus" -> {
                            status = (int) args[0];
                            yield null;
                        }
                        case "isCommitted" -> false;
                        case "sendError" -> {
                            status = (int) args[0];
                            yield null;
                        }
                        case "setHeader" -> {
                            headers.put((String) args[0], (String) args[1]);
                            yield null;
                        }
                        case "setContentLengthLong" -> null;
                        case "setContentType" -> {
                            contentType = (String) args[0];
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

        private String body() {
            return body.toString(StandardCharsets.US_ASCII);
        }
    }

    private static final class ByteArrayServletInputStream
            extends ServletInputStream {
        private final ByteArrayInputStream input;

        private ByteArrayServletInputStream(byte[] data) {
            input = new ByteArrayInputStream(data);
        }

        @Override
        public int read() throws IOException {
            return input.read();
        }

        @Override
        public boolean isFinished() {
            return input.available() == 0;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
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
