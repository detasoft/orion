package pro.deta.orion.transport.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.auth.InternalUserImpl;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.proxy.GitProxyConfiguration;
import pro.deta.orion.git.proxy.GitRepositoryFactory;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.Grant;
import pro.deta.orion.schema.acl.GrantExpression;
import pro.deta.orion.schema.acl.GrantKey;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.Connection;
import pro.deta.orion.schema.orion.v2.ConnectionReference;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;

import pro.deta.orion.test.integration.TestConfiguration;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class OrionAdminProxiesRouteTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    private final ObjectMapper mapper = new ObjectMapper();
    private final TestConfiguration desired = new TestConfiguration(runtime);
    private final GitStorage storage = GitStorage.inMemory(runtime.events());
    private final GitRepositories backend = new GitRepositories();
    private final GitRepositoryFactory factory = new GitRepositoryFactory(storage, java.util.Map.of());
    private final GitProxyConfiguration provider = new GitProxyConfiguration(factory, backend);
    private final OrionAdminProxiesRoute route =
            new OrionAdminProxiesRoute(provider, desired.editor(), null, null, mapper);
    private final OrionHttpRouteServlet servlet = new OrionHttpRouteServlet(
            new OrionHttpRouteRegistry(Set.of(route)), new OrionHttpResponseWriter(mapper));

    @Test
    void projectsTheBootstrapReferenceWithoutTransportSettings() throws Exception {
        GitProxyBinding binding = new GitProxyBinding(new RemoteAlias("config"),
                new GitProxyBinding.Bootstrap(), null);
        desired.publish(document(List.of(binding)), Optional.of("revision"));
        JsonNode response = mapper.readTree(get(context(grant(GrantKey.ADMIN))).body.toString());

        assertThat(response.at("/aliases/0")).isEqualTo(mapper.readTree("""
                {"scope":"system","alias":"config","upstream":"configuration","transport":"bootstrap",
                 "ref":null,"endpoint":"/r/proxy/system/config.git","status":"not-checked","observedAt":null}
                """));
        assertThat(backend.registeredNames()).isEmpty();
    }

    @Test
    void returnsOnlySafeSystemAliasFieldsThroughTheAuthorizedServletWithoutOpeningUpstreams() throws Exception {
        Connection.Ssh connection = Connection.Ssh.fromUpstream("upstream",
                URI.create("ssh://private-user@git.example:2222/config.git"), GitCredentialKind.PRIVATE_KEY,
                Optional.of("private-key-id"), Set.of("ssh-ed25519 AAAA"));
        GitProxyBinding binding = new GitProxyBinding(new RemoteAlias("configuration"), new GitProxyBinding.Ssh(
                new ConnectionReference(ConnectionReference.Scope.SYSTEM, "upstream"), "/config.git"), "main");
        OrionDocument base = document(List.of());
        desired.publish(new OrionDocument(new OrionDocument.SystemConfiguration(base.system().accessControl(),
                base.system().https(), base.system().secrets(), List.of(binding), List.of(connection),
                base.system().oidcProviders(), base.system().invitations()), List.of()),
                Optional.of("configuration-revision"));

        var response = get(context(grant(GrantKey.ADMIN)));

        assertThat(response.status).isEqualTo(200);
        JsonNode body = mapper.readTree(response.body.toString());
        assertThat(body.get("aliases").size()).isEqualTo(1);
        assertThat(body.get("aliases").get(0)).isEqualTo(mapper.readTree("""
                {"scope":"system","alias":"configuration","upstream":"ssh://git.example:2222/config.git",
                 "transport":"ssh","ref":"refs/heads/main","endpoint":"/r/proxy/system/configuration.git",
                 "status":"not-checked","observedAt":null}
                """));
        assertThat(response.body.toString()).doesNotContain("private-", "ssh-ed25519", "ciphertext", "cache");
        assertThat(backend.registeredNames()).isEmpty();
    }

    @Test
    void readsTheCurrentConfigurationAndKeepsAliasesSeparateFromOrdinaryRepositories() throws Exception {
        backend.register("team/repository", factory.create(
                RepositoryName.parse("team/repository"), storage).valueOrFailure("repository"));
        desired.publish(document(List.of()), Optional.empty());
        assertThat(mapper.readTree(get(context(grant(GrantKey.ADMIN))).body.toString())
                .get("aliases").isEmpty()).isTrue();
        var binding = new GitProxyBinding(new RemoteAlias("archive"),
                new GitProxyBinding.Direct(URI.create("file:///upstream.git"), GitCredentialKind.NONE,
                        Optional.empty(), Optional.empty()), "main");
        desired.publish(document(List.of(binding)), Optional.of("new-revision"));

        JsonNode body = mapper.readTree(get(context(grant(GrantKey.ADMIN))).body.toString());
        assertThat(body.get("aliases").get(0).get("alias").asText()).isEqualTo("archive");
        assertThat(backend.registeredNames()).containsExactly("team/repository");
    }

    @Test
    void rejectsAnonymousReadOnlyAndRepositoryScopedUsersBeforeReadingConfiguration() throws Exception {
        for (SecurityContext context : List.of(SecurityContext.createContext(), context(),
                context(grant(GrantKey.READ)),
                context(new Grant("repository-access", List.of(
                        new GrantExpression(GrantKey.REPOSITORY, "team/repository"),
                        new GrantExpression(GrantKey.READ, "true"),
                        new GrantExpression(GrantKey.READ_WRITE, "true")))))) {
            var response = get(context);
            assertThat(response.status).isEqualTo(403);
            assertThat(response.body.toString()).isEmpty();
        }
    }

    private OrionDocument document(List<GitProxyBinding> bindings) {
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                Optional.empty(), List.of(), bindings, List.of(), List.of(), List.of()), List.of());
        return desired.secrets().createSystem(document, "private-key-id", "private-ciphertext".toCharArray());
    }

    private Response get(SecurityContext context) throws Exception {
        HttpServletRequest request = stub(HttpServletRequest.class, (proxy, method, args) -> switch (method.getName()) {
            case "getMethod" -> "GET";
            case "getPathInfo" -> "/api/admin/proxies";
            case "getAttribute" -> OrionAuthorizationFilter.SECURITY_CONTEXT_ATTRIBUTE.equals(args[0]) ? context : null;
            case "toString" -> "proxy list request";
            default -> throw new UnsupportedOperationException(method.toString());
        });
        Response response = new Response();
        servlet.service(request, response.proxy());
        return response;
    }

    private static Grant grant(GrantKey key) {
        return new Grant("access", List.of(new GrantExpression(key, "true")));
    }

    private static SecurityContext context(Grant... grants) {
        return SecurityContext.createContext().withUserIdentity(new InternalUserImpl("operator", List.of(grants)));
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static final class Response {
        private int status;
        private final StringWriter body = new StringWriter();

        HttpServletResponse proxy() {
            return stub(HttpServletResponse.class, (proxy, method, args) -> switch (method.getName()) {
                case "setStatus", "sendError" -> { status = (int) args[0]; yield null; }
                case "setHeader", "setContentType" -> null;
                case "getWriter" -> new PrintWriter(body);
                default -> throw new UnsupportedOperationException(method.toString());
            });
        }
    }
}
