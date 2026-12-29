package pro.deta.orion.transport.http;

import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.auth.DefaultAccessControl;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.auth.UserIdentity;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.TeamId;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import pro.deta.orion.git.s3.GitProjectConfiguration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.List;

import static jakarta.servlet.http.HttpServletResponse.SC_CREATED;
import static jakarta.servlet.http.HttpServletResponse.SC_OK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionAdminCreateRepositoryRouteTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime events =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private final GitStorage storage = GitStorage.inMemory(events.events());
    private final GitProjectConfiguration provider = GitProjectConfiguration.forTests(storage);
    private final OrionAdminCreateRepositoryRoute route = new OrionAdminCreateRepositoryRoute(
            provider, StorageManagementFixture.create(events, provider, organizationDocument().organizations()),
            new ObjectMapper());

    private static OrionDocument organizationDocument() {
        User user = new User("root", null, null, null, List.of(), List.of(),
                DefaultAccessControl.create("unused").grants());
        OrionDocument.Repository repository = new OrionDocument.Repository("visible", "",
                OrionDocument.Repository.DEFAULT_BRANCH,
                List.of(), List.of(), List.of(), List.of(), java.util.Optional.empty());
        OrionDocument.Team team = new OrionDocument.Team(new TeamId("team"), "", List.of(), List.of(),
                List.of(repository));
        OrionDocument.Organization organization = new OrionDocument.Organization(new OrganizationId("acme"), "",
                List.of(user), List.of(), List.of(), List.of(team), List.of(), List.of(), List.of(), List.of());
        return new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl()), List.of(organization));
    }

    @Test
    void pullRequiresAuthenticationAndCannotCreateMissingRepositories() throws Exception {
        OrionAdminPullRepositoryRoute pull = new OrionAdminPullRepositoryRoute(
                StorageManagementFixture.create(events, provider, organizationDocument().organizations()),
                new ObjectMapper());
        String json = """
                {"name":"acme/team/missing","remote":"upstream","source":"refs/heads/main"}
                """;
        assertThat(pull.definition().urlPattern()).isEqualTo("/api/admin/repositories/pull");
        assertThat(pull.definition().methodNames()).containsExactly("POST");
        assertThat(pull.doPost(StorageManagementFixture.request(json, SecurityContext.createContext(), null))
                .status()).isEqualTo(403);
        SecurityContext root = SecurityContext.createContext().withUserIdentity(
                new InternalUserImpl("root", DefaultAccessControl.create("unused").grants()));
        assertThat(pull.doPost(StorageManagementFixture.request(json, root, null)).status()).isEqualTo(400);
        assertThat(provider.names()).isEmpty();
    }

    @Test
    void listsExistingRepositoriesInStableOrder() {
        provider.bindForTests(Map.of("zeta", storage, "internal/configuration", storage));
        provider.create("zeta").valueOrFailure("repository");
        provider.create("internal/configuration").valueOrFailure("repository");

        OrionHttpResponse response = route.doGet(request(""));

        assertThat(response.status()).isEqualTo(SC_OK);
        assertThat(response.body()).isEqualTo(Map.of(
                "repositories",
                List.of(
                        new OrionAdminCreateRepositoryRoute.RepositoryResponse("internal/configuration"),
                        new OrionAdminCreateRepositoryRoute.RepositoryResponse("zeta"))));
    }

    @Test
    void returnsCreatedOnlyForANewRepository() throws Exception {
        provider.bindForTests(Map.of("platform/console", storage));
        OrionHttpResponse response = route.doPost(request("platform/console"));

        assertThat(response.status()).isEqualTo(SC_CREATED);
        assertThat(response.body()).isEqualTo(Map.of("status", "ok", "created", true));
    }

    @Test
    void returnsOkWhenTheRepositoryAlreadyExists() throws Exception {
        provider.bindForTests(Map.of("platform/console", storage));
        route.doPost(request("platform/console"));

        OrionHttpResponse response = route.doPost(request("platform/console"));

        assertThat(response.status()).isEqualTo(SC_OK);
        assertThat(response.body()).isEqualTo(Map.of("status", "ok", "created", false));
    }

    @Test
    void createsAndListsTheCanonicalRepositoryName() throws Exception {
        provider.bindForTests(Map.of("team/repo", storage));
        OrionHttpResponse response = route.doPost(request("team%2Frepo"));

        assertThat(response.status()).isEqualTo(SC_CREATED);
        assertThat(provider.names()).containsExactly("team/repo");
        assertThat(route.doGet(request("")).body()).isEqualTo(Map.of(
                "repositories",
                List.of(new OrionAdminCreateRepositoryRoute.RepositoryResponse("team/repo"))));
    }

    @Test
    void rejectsInvalidNamesBeforeProviderCreation() {
        for (String name : List.of(
                "/repo", "repo.git", "Repo", "../repo", "%2E%2E/repo", "%GG")) {
            assertThatThrownBy(() -> route.doPost(request(name)))
                    .as("repository name %s", name)
                    .isInstanceOf(IllegalArgumentException.class);
        }

        assertThat(provider.names()).isEmpty();
    }

    @Test
    void filtersOrganizationRepositoriesAndRejectsCrossOrganizationCreation() throws Exception {
        provider.bindForTests(Map.of(
                "acme/team/visible", storage, "other/team/hidden", storage, "orion", storage));
        provider.create("acme/team/visible").valueOrFailure("repository");
        provider.create("other/team/hidden").valueOrFailure("repository");
        provider.create("orion").valueOrFailure("repository");
        InternalUserImpl identity = new InternalUserImpl("root", new OrganizationId("acme"),
                () -> organizationDocument());
        assertThat(route.doGet(request("", identity)).body()).isEqualTo(Map.of("repositories",
                List.of(new OrionAdminCreateRepositoryRoute.RepositoryResponse("acme/team/visible"))));
        assertThat(route.doPost(request("other/team/new", identity)).status()).isEqualTo(403);
        provider.bindForTests(Map.of("acme/team/visible", storage, "other/team/hidden", storage,
                "orion", storage, "acme/team/new", storage));
        assertThat(route.doPost(request("acme/team/new", identity)).status()).isEqualTo(201);
        assertThat(provider.names()).doesNotContain("other/team/new");
    }

    @Test
    void listsOnlyRepositoriesReadableByTheSystemUser() throws Exception {
        provider.bindForTests(Map.of("visible", storage, "hidden", storage));
        provider.create("visible").valueOrFailure("repository");
        provider.create("hidden").valueOrFailure("repository");
        UserIdentity reader = new InternalUserImpl("reader", List.of(new Grant("read-visible", List.of(
                new GrantExpression(GrantKey.REPOSITORY, "visible"),
                new GrantExpression(GrantKey.READ, "true")))));

        OrionHttpResponse response = route.doGet(request("", reader));

        assertThat(response.status()).isEqualTo(SC_OK);
        assertThat(response.body()).isEqualTo(Map.of("repositories", List.of(
                new OrionAdminCreateRepositoryRoute.RepositoryResponse("visible"))));
        assertThat(route.doPost(request("new", reader)).status()).isEqualTo(403);
        assertThat(provider.names()).containsExactly("hidden", "visible");
    }

    @Test
    void emptySystemUserListingPreservesAnonymousAndCreationRestrictions() throws Exception {
        provider.bindForTests(Map.of("hidden", storage));
        provider.create("hidden").valueOrFailure("repository");
        UserIdentity reader = new InternalUserImpl("reader", List.of());
        OrionHttpResponse response = route.doGet(request("", reader));
        assertThat(response.status()).isEqualTo(SC_OK);
        assertThat(response.body()).isEqualTo(Map.of("repositories", List.of()));
        assertThat(route.definition().authorization().allows(request("", SecurityContext.ANONYMOUS))).isFalse();
        for (UserIdentity identity : List.of(SecurityContext.ANONYMOUS, reader)) {
            assertThat(route.doPost(request("acme/team/new", identity)).status()).isEqualTo(403);
        }
        assertThat(provider.names()).containsExactly("hidden");
    }

    private static HttpServletRequest request(String name) {
        return request(name, new InternalUserImpl("root",
                DefaultAccessControl.create("unused").grants()));
    }

    private static HttpServletRequest request(String name, UserIdentity identity) {
        byte[] body = ("{\"name\":\"" + name + "\"}").getBytes(StandardCharsets.UTF_8);
        return HttpServletRequest.class.cast(Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getAttribute" -> SecurityContext.createContext().withUserIdentity(identity);
                    case "getInputStream" -> new ByteArrayServletInputStream(body);
                    case "toString" -> "repository request";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.toString());
                }));
    }

    private static final class ByteArrayServletInputStream extends ServletInputStream {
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
}
