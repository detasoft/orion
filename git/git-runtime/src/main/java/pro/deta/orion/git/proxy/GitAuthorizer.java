package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.util.Map;
import java.util.Set;

@FunctionalInterface
public interface GitAuthorizer {
    static GitAuthorizer token(Map<String, String> environment, String reference) {
        return GitAuthorizerFactory.token(new BootstrapSecretResolver(environment), reference);
    }

    static GitAuthorizer sshKey(Map<String, String> environment, String reference, Set<String> knownHosts) {
        return GitAuthorizerFactory.ssh(GitCredentialKind.PRIVATE_KEY, environment, reference, knownHosts);
    }

    static GitAuthorizer sshKey(OrionKeyMaterial material, KeyMaterialId key, Set<String> knownHosts) {
        return GitAuthorizerFactory.sshKey(material, key, knownHosts);
    }

    static GitAuthorizer sshPassword(Map<String, String> environment, String reference, Set<String> knownHosts) {
        return GitAuthorizerFactory.ssh(GitCredentialKind.PASSWORD, environment, reference, knownHosts);
    }

    default Set<String> knownHosts() {
        return Set.of();
    }

    static GitAuthorizer none() {
        return GitAuthorizerFactory.NONE;
    }

    GitCredentials authorize() throws Exception;
}
