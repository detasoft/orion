package pro.deta.orion.git.proxy;

import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Supplier;

final class GitAuthorizerFactory {
    private GitAuthorizerFactory() {}

    static GitAuthorizer bootstrap(BootstrapGitLocation location, BootstrapSecretResolver resolver) {
        if (location.githubApp() != null) return location.githubApp().authorizer(resolver);
        return create(location, () -> {
            try (BootstrapSecret secret = resolver.resolve(
                    "Remote Git credential", location.credentialReference())) {
                return secret.copy();
            }
        });
    }

    static GitAuthorizer create(BootstrapGitLocation location, Supplier<char[]> secret) {
        if (location.credentialKind() == GitCredentialKind.NONE) return GitCredentials::none;
        return () -> {
            char[] value = secret.get();
            try {
                return new GitCredentials(location.credentialKind(),
                        Objects.requireNonNullElse(location.credentialUsername(), ""), value);
            } finally {
                Arrays.fill(value, '\0');
            }
        };
    }
}
