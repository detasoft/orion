package pro.deta.orion.transport.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.auth.StorageManagement;

import java.io.IOException;
import java.util.Map;

public final class OrionAdminPullRepositoryRoute extends AbstractOrionHttpRoute {
    private final StorageManagement management;
    private final ObjectMapper mapper;

    @Inject
    public OrionAdminPullRepositoryRoute(StorageManagement management, ObjectMapper mapper) {
        super(OrionAdminPaths.REPOSITORIES + "/pull", OrionHttpRouteDefinition.Authorization.AUTHENTICATED,
                OrionHttpRouteDefinition.Method.POST);
        this.management = management;
        this.mapper = mapper;
    }

    @Override
    protected OrionHttpResponse doPost(HttpServletRequest request) throws IOException {
        String type = request.getContentType();
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
            return OrionHttpResponse.empty(415);
        }
        Object actor = request.getAttribute(OrionAuthorizationFilter.SECURITY_CONTEXT_ATTRIBUTE);
        if (!(actor instanceof SecurityContext context)) return OrionHttpResponse.empty(403);
        PullRequest input = mapper.readValue(request.getInputStream(), PullRequest.class);
        if (input == null || input.name() == null || input.remote() == null || input.source() == null) {
            throw new HttpRequestValidationException("Repository, remote and source branch are required");
        }
        StorageManagement.Outcome<String> result =
                management.pull(context, input.name(), input.remote(), input.source());
        return result instanceof StorageManagement.Success<String> success
                ? OrionHttpResponse.ok(Map.of("commit", success.value()))
                : OrionAdminCreateRepositoryRoute.storageFailure((StorageManagement.Failure<?>) result);
    }

    private record PullRequest(String name, String remote, String source) {}
}
