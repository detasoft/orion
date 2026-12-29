package pro.deta.orion.transport.http;

import com.fasterxml.jackson.databind.ObjectMapper;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import jakarta.inject.Singleton;
import pro.deta.orion.lifecycle.OrionApplicationLifecycle;
import pro.deta.orion.util.LogInitializer;

@Module
public class OrionHttpModule {
    @Provides
    @IntoSet
    static OrionHttpRoute tasksRoute(OrionAdminTasksRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute acmeConfigurationRoute(OrionAdminAcmeConfigurationRoute route) {
        return route;
    }

    @Provides
    @jakarta.inject.Named("acmeCommands")
    static pro.deta.orion.command.CommandNode acmeCommands(AcmeCommandCatalog catalog) {
        return catalog.commandTree();
    }

    @Provides
    static LogInitializer logInitializer() {
        return OrionApplicationLifecycle.BOOTSTRAP.getLogInitializer();
    }

    @Provides
    @IntoSet
    static OrionHttpRoute logsRoute(OrionAdminLogsRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute providerConfigurationRoute(OrionAdminOidcRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute oidcRoute(OrionOidcRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute invitationsRoute(OrionAdminInvitationsRoute route) {
        return route;
    }

    @Provides
    @Singleton
    static ObjectMapper objectMapper() {
        return new ObjectMapper();
    }

    @Provides
    @IntoSet
    static OrionHttpRoute acmeHttpChallengeRoute(AcmeHttpChallengeRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute gitRoute(OrionGitRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute tokenRoute(OrionAdminIssueTokenRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute accessControlRoute(OrionAdminAccessControlRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute configurationStatusRoute(OrionAdminConfigurationStatusRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute createOrUpdateUserRoute(OrionAdminCreateOrUpdateUserRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute createRepositoryRoute(OrionAdminCreateRepositoryRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute pullRepositoryRoute(OrionAdminPullRepositoryRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute storageConnectionsRoute(OrionStorageConnectionsRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute proxiesRoute(OrionAdminProxiesRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute decisionsRoute(OrionAdminDecisionsRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute routesRoute(OrionAdminRoutesRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute transportsRoute(OrionAdminTransportsRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute lifecycleStateRoute(OrionAdminLifecycleStateRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute shutdownRoute(OrionAdminShutdownRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute acmeCertificateRoute(OrionAdminAcmeCertificateRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute keyMaterialRoute(OrionAdminKeyMaterialRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute configurationSchemaRoute(OrionConfigurationSchemaRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute accessControlSchemaRoute(OrionAccessControlSchemaRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute sessionHostDownloadRoute(SessionHostDownloadRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute frontendRoute(OrionFrontendRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute agentControlRoute(AgentControlRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute sessionListRoute(SessionListRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute sessionEventsRoute(SessionEventsRoute route) {
        return route;
    }

    @Provides
    @IntoSet
    static OrionHttpRoute sessionCommandsRoute(SessionCommandsRoute route) {
        return route;
    }

}
