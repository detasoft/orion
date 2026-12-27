package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.keymaterial.KeyMaterialEntry;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

final class GitAuthorizerFactory {
    private GitAuthorizerFactory() {}

    static GitAuthorizer bootstrap(BootstrapGitLocation location, BootstrapSecretResolver resolver) {
        if (location.githubApp() != null) return location.githubApp().authorizer(resolver);
        return create(location, secret(resolver, location.credentialReference()));
    }

    static GitAuthorizer token(BootstrapSecretResolver resolver, String reference) {
        return new SecretAuthorizer(GitCredentialKind.TOKEN, "", secret(resolver, reference), Set.of());
    }

    static GitAuthorizer ssh(GitCredentialKind kind, Map<String, String> environment, String reference,
            Set<String> knownHosts) {
        return new SecretAuthorizer(kind, "", secret(new BootstrapSecretResolver(environment), reference),
                trustedKeys(knownHosts));
    }

    static GitAuthorizer sshKey(OrionKeyMaterial material, KeyMaterialId key, Set<String> knownHosts) {
        return new NamedKeyAuthorizer(Objects.requireNonNull(material), Objects.requireNonNull(key),
                trustedKeys(knownHosts));
    }

    private static Set<String> trustedKeys(Set<String> knownHosts) {
        Set<String> keys = GitProxyBinding.canonicalKnownHosts(knownHosts);
        if (keys.isEmpty()) throw new IllegalArgumentException("SSH requires a trusted host key");
        return keys;
    }

    private static Supplier<char[]> secret(BootstrapSecretResolver resolver, String reference) {
        return () -> {
            try (BootstrapSecret secret = resolver.resolve("Remote Git credential", reference)) {
                return secret.copy();
            }
        };
    }

    static GitAuthorizer create(BootstrapGitLocation location, Supplier<char[]> secret) {
        if (location.credentialKind() == GitCredentialKind.NONE) return GitAuthorizer.none();
        return new SecretAuthorizer(location.credentialKind(),
                Objects.requireNonNullElse(location.credentialUsername(), ""), secret, location.knownHosts());
    }

    private record NamedKeyAuthorizer(OrionKeyMaterial material, KeyMaterialId key,
            Set<String> knownHosts) implements GitAuthorizer {
        @Override
        public GitCredentials authorize() throws GeneralSecurityException {
            KeyMaterialEntry entry = material.read(material.resolve(key));
            if (!entry.purposes().contains(KeyMaterialPurpose.SSH_CLIENT)) {
                throw new GeneralSecurityException("Key is not authorized for SSH_CLIENT: " + entry.id());
            }
            return GitCredentials.sshKey(entry.keyPair());
        }
    }

    private record SecretAuthorizer(GitCredentialKind kind, String username, Supplier<char[]> secret,
            Set<String> knownHosts) implements GitAuthorizer {
        @Override
        public GitCredentials authorize() {
            char[] value = secret.get();
            try {
                return new GitCredentials(kind, username, value);
            } finally {
                Arrays.fill(value, '\0');
            }
        }
    }
}
