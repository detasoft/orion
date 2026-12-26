package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitCredentials;

@FunctionalInterface
interface GitAuthorizer {
    GitCredentials authorize() throws Exception;
}
