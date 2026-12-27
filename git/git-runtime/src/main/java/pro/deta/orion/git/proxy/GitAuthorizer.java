package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitCredentials;

import java.util.Map;

@FunctionalInterface
public interface GitAuthorizer {
    static GitAuthorizer token(Map<String, String> environment, String reference) {
        return GitAuthorizerFactory.token(new BootstrapSecretResolver(environment), reference);
    }

    static GitAuthorizer none() {
        return GitCredentials::none;
    }

    GitCredentials authorize() throws Exception;
}
