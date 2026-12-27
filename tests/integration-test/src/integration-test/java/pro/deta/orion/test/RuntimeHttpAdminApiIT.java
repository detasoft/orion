package pro.deta.orion.test;

import pro.deta.orion.schema.acl.CredentialType;
import pro.deta.orion.internal.UserEmail;


import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.auth.PlainRootTokenAccessForTests;
import pro.deta.orion.auth.AccessControlUserUpdate;
import pro.deta.orion.auth.AccessControlCredentialUpdate;
import pro.deta.orion.crypto.OrionPasswordHashingService;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.test.integration.git.GitHttpTestServer;
import pro.deta.orion.test.integration.git.GitRepositoryFixture;
import pro.deta.orion.schema.orion.OrionDocumentCodec;

import java.net.HttpURLConnection;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class RuntimeHttpAdminApiIT {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void proxyCredentialIsEncryptedInConfigurationCommitAndHiddenFromResponses() throws Exception {
        Path repositories = tempDir.resolve("upstreams");
        GitRepositoryFixture.seedBareRepository(repositories.resolve("upstream.git"), tempDir.resolve("seed"),
                "main", Map.of("file", "content".getBytes(StandardCharsets.UTF_8)));
        try (GitHttpTestServer upstream = GitHttpTestServer.start(repositories);
             RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                     RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("proxy-secret")))) {
            String token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);
            JsonNode before = OBJECT_MAPPER.readTree(RuntimeHttpTestSupport.request(
                    "GET", orion.httpUrl("/api/admin/proxies"), TestBearerTokens.bearer(token)).body());
            Map<String, Object> create = Map.of("action", "create", "scope", "system",
                    "revision", before.get("revision").asText(), "alias", "archive",
                    "upstream", upstream.repositoryUrl("upstream.git"), "ref", "main",
                    "credentialKind", "TOKEN", "credential", "private-proxy-value");
            RuntimeHttpTestSupport.HttpResponse saved = proxyCommand(orion, token, create);
            assertThat(saved.status()).isEqualTo(HttpURLConnection.HTTP_CREATED);
            assertThat(saved.body()).doesNotContain("private-proxy-value");

            pro.deta.orion.git.nativestorage.NativeGitRepository repository = orion.repositoryProvider()
                    .find("bootstrap-config").valueOrFailure("repository");
            byte[] persisted = repository.ref(orion.configuration().getBootstrap().getConfiguration().selectedRef()).read(
                    file -> file.entry("orion.xml").readBytes());
            String xml = new String(persisted, StandardCharsets.UTF_8);
            assertThat(xml).doesNotContain("private-proxy-value");
            OrionDocument stored = OrionDocumentCodec.read(new ByteArrayInputStream(persisted));
            assertThat(stored.system().secrets()).hasSize(1);
            ConfigurationSecrets secrets = new ConfigurationSecrets(() -> stored,
                    orion.identity().material());
            String secretId = stored.system().proxies().getFirst().secret(stored.system()).orElseThrow();
            assertThat(secrets.resolveSystem(stored, secretId))
                    .isEqualTo("private-proxy-value".toCharArray());
            JsonNode after = OBJECT_MAPPER.readTree(RuntimeHttpTestSupport.request(
                    "GET", orion.httpUrl("/api/admin/proxies"), TestBearerTokens.bearer(token)).body());
            assertThat(after.get("revision").asText()).isNotEqualTo(before.get("revision").asText());
            assertThat(after.toString()).doesNotContain("private-proxy-value");
        }
    }

    @Test
    void adminProxyCommandsPersistAndRecoverAcrossRetryAndRestart() throws Exception {
        Path upstream = tempDir.resolve("upstream.git");
        GitRepositoryFixture.seedBareRepository(upstream, tempDir.resolve("seed"), "main",
                Map.of("file", "content".getBytes(StandardCharsets.UTF_8)));
        var configuration = RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("proxy-admin"));
        String token;
        try (var orion = RuntimeHttpTestSupport.start(configuration)) {
            token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);
            var listing = RuntimeHttpTestSupport.request("GET", orion.httpUrl("/api/admin/proxies"),
                    TestBearerTokens.bearer(token));
            assertThat(listing.status()).isEqualTo(200);
            String revision = OBJECT_MAPPER.readTree(listing.body()).get("revision").asText();
            Map<String, Object> create = Map.of("action", "create", "scope", "system", "revision", revision,
                    "alias", "archive", "upstream", upstream.toUri().toString(), "ref", "main",
                    "credentialKind", "NONE");
            assertThat(proxyCommand(orion, null, create).status()).isEqualTo(403);
            var wrongScope = new java.util.LinkedHashMap<>(create);
            wrongScope.put("scope", "organization");
            assertThat(proxyCommand(orion, token, wrongScope).status()).isEqualTo(400);

            var saved = proxyCommand(orion, token, create);
            assertThat(saved.status()).isEqualTo(201);
            JsonNode result = OBJECT_MAPPER.readTree(saved.body());
            assertThat(result.get("status").asText()).isEqualTo("saved");
            assertThat(result.at("/alias/status").asText()).isEqualTo("success");
            assertThat(result.at("/alias/endpoint").asText()).isEqualTo("/r/proxy/system/archive.git");
            assertThat(saved.body()).doesNotContain("bootstrap/proxy-", "secret", "credential");
            String savedRevision = result.get("revision").asText();
            assertThat(savedRevision).isNotEqualTo(revision);
            assertThat(proxyCommand(orion, token, create).status()).isEqualTo(409);

            Map<String, Object> retry = Map.of("action", "retry", "scope", "system",
                    "revision", savedRevision, "alias", "archive");
            Path offline = tempDir.resolve("offline.git");
            Files.move(upstream, offline);
            try {
                var unavailable = proxyCommand(orion, token, retry);
                assertThat(unavailable.status()).isEqualTo(200);
                assertThat(OBJECT_MAPPER.readTree(unavailable.body()).at("/alias/status").asText())
                        .isEqualTo("unavailable");
            } finally {
                Files.move(offline, upstream);
            }
            var recovered = proxyCommand(orion, token, retry);
            assertThat(recovered.status()).isEqualTo(200);
            assertThat(OBJECT_MAPPER.readTree(recovered.body()).at("/alias/status").asText())
                    .isEqualTo("success");
            assertThat(OBJECT_MAPPER.readTree(recovered.body()).get("revision").asText()).isEqualTo(savedRevision);
            orion.accessControlService().onStop();
            orion.accessControlService().onStart();
            assertThat(adminAcl(orion, token).body()).contains("archive");
            assertThat(orion.repositoryProvider().registeredNames())
                    .noneMatch(name -> name.startsWith("bootstrap/proxy-"));
        }
        try (var restarted = RuntimeHttpTestSupport.start(configuration)) {
            var listing = RuntimeHttpTestSupport.request("GET", restarted.httpUrl("/api/admin/proxies"),
                    TestBearerTokens.bearer(token));
            assertThat(listing.status()).isEqualTo(200);
            JsonNode aliases = OBJECT_MAPPER.readTree(listing.body()).get("aliases");
            assertThat(aliases.size()).isEqualTo(1);
            assertThat(aliases.get(0).get("alias").asText()).isEqualTo("archive");
            assertThat(aliases.get(0).get("status").asText()).isEqualTo("success");
        }
    }

    private static RuntimeHttpTestSupport.HttpResponse proxyCommand(
            RuntimeHttpTestSupport.StartedOrion orion, String token, Map<String, Object> command) throws Exception {
        return RuntimeHttpTestSupport.request("POST", orion.httpUrl("/api/admin/proxies"),
                token == null ? null : TestBearerTokens.bearer(token), "application/json",
                OBJECT_MAPPER.writeValueAsBytes(command));
    }

    @Test
    void runtimeAdminApiEnforcesBearerAuthorizationAndServesRouteContract() throws Exception {
        try (RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("orion")))) {
            String token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);

            RuntimeHttpTestSupport.HttpResponse aclWithoutToken =
                    RuntimeHttpTestSupport.request("GET", orion.httpUrl("/api/admin/acl"), null);
            assertThat(aclWithoutToken.status()).isEqualTo(HttpURLConnection.HTTP_FORBIDDEN);

            RuntimeHttpTestSupport.HttpResponse aclWithToken = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/acl"),
                    TestBearerTokens.bearer(token));
            assertThat(aclWithToken.status()).isEqualTo(HttpURLConnection.HTTP_OK);
            assertThat(aclWithToken.contentType()).startsWith("application/xml");
            assertThat(aclWithToken.body()).contains("<orion schemaVersion=\"2\">");

            RuntimeHttpTestSupport.HttpResponse routes = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/routes"),
                    TestBearerTokens.bearer(token));
            assertThat(routes.status()).isEqualTo(HttpURLConnection.HTTP_OK);
            assertThat(routes.contentType()).startsWith("application/json");
            JsonNode routeTable = OBJECT_MAPPER.readTree(routes.body()).get("routes");
            assertThat(routeWithPattern(routeTable, "/api/admin/acl").get("methods").toString())
                    .isEqualTo("[\"GET\"]");
            assertThat(routeWithPattern(routeTable, "/api/admin/routes").get("authorization").asText())
                    .isEqualTo("application-admin");
            assertThat(routeWithPattern(routeTable, "/api/admin/lifecycle/state").get("authorization").asText())
                    .isEqualTo("application-admin");

            RuntimeHttpTestSupport.HttpResponse wrongMethod = RuntimeHttpTestSupport.request(
                    "PUT",
                    orion.httpUrl("/api/admin/acl"),
                    TestBearerTokens.bearer(token));
            assertThat(wrongMethod.status()).isEqualTo(HttpURLConnection.HTTP_BAD_METHOD);
            assertThat(wrongMethod.allow()).isEqualTo("GET");

            RuntimeHttpTestSupport.HttpResponse unknownPath = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/missing"),
                    TestBearerTokens.bearer(token));
            assertThat(unknownPath.status()).isEqualTo(HttpURLConnection.HTTP_NOT_FOUND);

            RuntimeHttpTestSupport.HttpResponse invalidToken = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/acl"),
                    TestBearerTokens.bearer("invalid-token"));
            assertThat(invalidToken.status()).isEqualTo(HttpURLConnection.HTTP_FORBIDDEN);
        }
    }

    @Test
    void adminRepositoryApiRejectsUnauthorizedAndInvalidCreateRequestsWithoutSideEffects() throws Exception {
        Path orionRoot = tempDir.resolve("orion-repository-api");
        try (RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                RuntimeHttpTestSupport.httpOnlyConfiguration(orionRoot))) {
            String token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);

            RuntimeHttpTestSupport.HttpResponse withoutToken = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/repositories"),
                    null,
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("name", "denied-admin-project")));
            assertThat(withoutToken.status()).isEqualTo(HttpURLConnection.HTTP_FORBIDDEN);
            assertThat(orion.component().gitProjects().exists("denied-admin-project")).isFalse();

            RuntimeHttpTestSupport.HttpResponse missingName = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/repositories"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    "{}".getBytes(StandardCharsets.UTF_8));
            assertThat(missingName.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);

            RuntimeHttpTestSupport.HttpResponse blankName = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/repositories"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("name", "   ")));
            assertThat(blankName.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);

            RuntimeHttpTestSupport.HttpResponse invalidJson = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/repositories"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    "{\"name\":\"malformed-project\"".getBytes(StandardCharsets.UTF_8));
            assertThat(invalidJson.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);
            assertThat(orion.component().gitProjects().exists("malformed-project")).isFalse();
            TestRuntimeBootstrap.updateConfiguration(orion.component(),
                    orion.component().configurationEditor().current().revision(),
                    pro.deta.orion.internal.ChangeMetadata.EMPTY,
                    document -> TestRuntimeBootstrap.withProject(document, "acme/team/existing", "main"));

            RuntimeHttpTestSupport.HttpResponse validCreate = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/repositories"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("name", "acme/team/created-project")));
            assertThat(validCreate.status()).isEqualTo(HttpURLConnection.HTTP_CREATED);
            assertThat(orion.component().gitProjects().exists("acme/team/created-project")).isTrue();
        }
    }

    @Test
    void adminUserApiRejectsUnauthorizedAndInvalidRequestsWithoutAclChanges() throws Exception {
        try (RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("orion-user-api")))) {
            String token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);
            String baselineAcl = adminAcl(orion, token).body();

            RuntimeHttpTestSupport.HttpResponse withoutToken = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/users"),
                    null,
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("id", "denied-admin-user")));
            assertThat(withoutToken.status()).isEqualTo(HttpURLConnection.HTTP_FORBIDDEN);
            assertAclUnchanged(orion, token, baselineAcl);

            RuntimeHttpTestSupport.HttpResponse missingId = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/users"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    "{}".getBytes(StandardCharsets.UTF_8));
            assertThat(missingId.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);
            assertAclUnchanged(orion, token, baselineAcl);

            RuntimeHttpTestSupport.HttpResponse blankId = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/users"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("id", "   ")));
            assertThat(blankId.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);
            assertAclUnchanged(orion, token, baselineAcl);

            RuntimeHttpTestSupport.HttpResponse blankRepositoryGrant = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/users"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of(
                            "id", "broken-grant-user",
                            "repositories", List.of(Map.of(
                                    "repository", "   ",
                                    "read", true)))));
            assertThat(blankRepositoryGrant.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);
            assertAclUnchanged(orion, token, baselineAcl);

            RuntimeHttpTestSupport.HttpResponse invalidJson = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/users"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    "{\"id\":\"malformed-user\"".getBytes(StandardCharsets.UTF_8));
            assertThat(invalidJson.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);
            assertAclUnchanged(orion, token, baselineAcl);

            RuntimeHttpTestSupport.HttpResponse validCreate = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/users"),
                    TestBearerTokens.bearer(token),
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("id", "created-admin-user")));
            assertThat(validCreate.status()).isEqualTo(HttpURLConnection.HTTP_CREATED);
            assertThat(adminAcl(orion, token).body()).contains("created-admin-user");
        }
    }

    @Test
    void bearerTokenExpiresAndFreshTokenRestoresAdminAccess() throws Exception {
        try (RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("orion-token-lifecycle")))) {
            String shortLivedToken = TestBearerTokens.issueRootToken(orion.accessControlService(),
                    orion.component().configurationEditor(), 1);

            RuntimeHttpTestSupport.HttpResponse authorized = adminAcl(orion, shortLivedToken);
            assertThat(authorized.status()).isEqualTo(HttpURLConnection.HTTP_OK);

            RuntimeHttpTestSupport.HttpResponse expired = waitForForbiddenAdminAcl(orion, shortLivedToken);
            assertThat(expired.status()).isEqualTo(HttpURLConnection.HTTP_FORBIDDEN);

            String freshToken = TestBearerTokens.issueRootToken(orion.accessControlService(),
                    orion.component().configurationEditor(), 600);
            RuntimeHttpTestSupport.HttpResponse restored = adminAcl(orion, freshToken);
            assertThat(restored.status()).isEqualTo(HttpURLConnection.HTTP_OK);
        }
    }

    @Test
    void tokenApiRejectsInvalidCredentialsAndExpirationBeforeIssuingFreshToken() throws Exception {
        try (RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("orion-token-api")))) {
            RuntimeHttpTestSupport.HttpResponse withoutBasic = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/token"),
                    null,
                    "application/json",
                    "{}".getBytes(StandardCharsets.UTF_8));
            assertThat(withoutBasic.status()).isEqualTo(HttpURLConnection.HTTP_UNAUTHORIZED);

            RuntimeHttpTestSupport.HttpResponse malformedBasic = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/token"),
                    "Basic not-base64",
                    "application/json",
                    "{}".getBytes(StandardCharsets.UTF_8));
            assertThat(malformedBasic.status()).isEqualTo(HttpURLConnection.HTTP_UNAUTHORIZED);

            RuntimeHttpTestSupport.HttpResponse wrongPassword = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/token"),
                    basic("root", "wrong-password".toCharArray()),
                    "application/json",
                    "{}".getBytes(StandardCharsets.UTF_8));
            assertThat(wrongPassword.status()).isEqualTo(HttpURLConnection.HTTP_UNAUTHORIZED);

            RuntimeHttpTestSupport.HttpResponse recoveryPassword = RuntimeHttpTestSupport.request(
                    "POST", orion.httpUrl("/api/admin/token"), rootBasic(orion),
                    "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            assertThat(recoveryPassword.status()).isEqualTo(HttpURLConnection.HTTP_UNAUTHORIZED);

            char[] password = "token-user-password".toCharArray();
            String hash = new OrionPasswordHashingService().calculateHash(password);
            AccessControlUserUpdate update = new AccessControlUserUpdate(
                "token-user", "token-user@example.test",
                List.of(new AccessControlCredentialUpdate(CredentialType.ARGON2, hash)), List.of());
            TestRuntimeBootstrap.withAccess(orion.component().configurationEditor(),
                    new pro.deta.orion.internal.ChangeMetadata(
                            new UserEmail(update.id(), update.email()),
                            "createOrUpdateUser() " + update.id()),
                    edit -> {
                        edit.createOrUpdateUser(update);
                        edit.apply();
                        return null;
                    });
            RuntimeHttpTestSupport.HttpResponse invalidExpiration = RuntimeHttpTestSupport.request(
                    "POST",
                    orion.httpUrl("/api/admin/token"),
                    basic("token-user", password),
                    "application/json",
                    OBJECT_MAPPER.writeValueAsBytes(Map.of("expiresInSeconds", 0)));
            assertThat(invalidExpiration.status()).isEqualTo(HttpURLConnection.HTTP_BAD_REQUEST);
            String userToken = TestBearerTokens.issueToken(
                    orion.httpUrl("/api/admin/token"), "token-user", password, 600);
            assertThat(orion.accessControlService().verifyToken(userToken.getBytes(StandardCharsets.UTF_8)))
                    .isInstanceOf(pro.deta.orion.auth.TokenAuthenticationResult.Success.class);

            String freshToken = TestBearerTokens.issueRootToken(orion.accessControlService(),
                    orion.component().configurationEditor(), 600);
            assertThat(adminAcl(orion, freshToken).status()).isEqualTo(HttpURLConnection.HTTP_OK);
        }
    }

    @Test
    void adminApiRemainsAccessibleAndReportsRuntimeLifecycleState() throws Exception {
        try (RuntimeHttpTestSupport.StartedOrion orion = RuntimeHttpTestSupport.start(
                RuntimeHttpTestSupport.httpOnlyConfiguration(tempDir.resolve("orion")))) {
            String token = TestBearerTokens.issueRootToken(orion.accessControlService(), orion.component().configurationEditor(), 600);

            RuntimeHttpTestSupport.HttpResponse lifecycleState = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/lifecycle/state"),
                    TestBearerTokens.bearer(token));
            assertThat(lifecycleState.status()).isEqualTo(HttpURLConnection.HTTP_OK);
            assertThat(lifecycleState.contentType()).startsWith("text/plain");
            assertThat(lifecycleState.body()).contains("orion: RUNNING");
            assertThat(lifecycleState.body()).contains("executor: RUNNING");
            assertThat(lifecycleState.body()).contains("event-manager: RUNNING");
            assertThat(lifecycleState.body()).contains("access-control: RUNNING");
            assertThat(lifecycleState.body()).contains("transports: RUNNING");
            assertThat(lifecycleState.body()).contains("git-native: DISABLED");
            assertThat(lifecycleState.body()).contains("git-ssh: DISABLED");
            assertThat(lifecycleState.body()).contains("http: RUNNING");

            RuntimeHttpTestSupport.HttpResponse acl = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/acl"),
                    TestBearerTokens.bearer(token));
            assertThat(acl.status()).isEqualTo(HttpURLConnection.HTTP_OK);

            RuntimeHttpTestSupport.HttpResponse routes = RuntimeHttpTestSupport.request(
                    "GET",
                    orion.httpUrl("/api/admin/routes"),
                    TestBearerTokens.bearer(token));
            assertThat(routes.status()).isEqualTo(HttpURLConnection.HTTP_OK);
        }
    }

    private static JsonNode routeWithPattern(JsonNode routes, String pattern) {
        for (JsonNode route : routes) {
            if (pattern.equals(route.get("urlPattern").asText())) {
                return route;
            }
        }
        throw new AssertionError("Route not found: " + pattern);
    }

    private static RuntimeHttpTestSupport.HttpResponse adminAcl(RuntimeHttpTestSupport.StartedOrion orion, String token)
            throws Exception {
        return RuntimeHttpTestSupport.request(
                "GET",
                orion.httpUrl("/api/admin/acl"),
                TestBearerTokens.bearer(token));
    }

    private static String rootBasic(RuntimeHttpTestSupport.StartedOrion orion) {
        char[] rootPassword = orion.accessControlService().plainRootToken(PlainRootTokenAccessForTests.create());
        try {
            return basic("root", rootPassword);
        } finally {
            Arrays.fill(rootPassword, '\0');
        }
    }

    private static String basic(String username, char[] password) {
        byte[] credentials = (username + ":" + String.valueOf(password)).getBytes(StandardCharsets.UTF_8);
        try {
            return "Basic " + Base64.getEncoder().encodeToString(credentials);
        } finally {
            Arrays.fill(credentials, (byte) 0);
        }
    }

    private static void assertAclUnchanged(
            RuntimeHttpTestSupport.StartedOrion orion,
            String token,
            String expectedAcl) throws Exception {
        RuntimeHttpTestSupport.HttpResponse acl = adminAcl(orion, token);
        assertThat(acl.status()).isEqualTo(HttpURLConnection.HTTP_OK);
        assertThat(acl.body()).isEqualTo(expectedAcl);
    }

    private static RuntimeHttpTestSupport.HttpResponse waitForForbiddenAdminAcl(
            RuntimeHttpTestSupport.StartedOrion orion,
            String token) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        RuntimeHttpTestSupport.HttpResponse response;
        do {
            response = adminAcl(orion, token);
            if (response.status() == HttpURLConnection.HTTP_FORBIDDEN) {
                return response;
            }
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        return response;
    }
}
