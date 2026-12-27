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
        return create(location, secret(resolver, location.credentialReference()));
    }

    static GitAuthorizer token(BootstrapSecretResolver resolver, String reference) {
        return create(GitCredentialKind.TOKEN, "", secret(resolver, reference));
    }

    private static Supplier<char[]> secret(BootstrapSecretResolver resolver, String reference) {
        return () -> {
            try (BootstrapSecret secret = resolver.resolve("Remote Git credential", reference)) {
                return secret.copy();
            }
        };
    }

    static GitAuthorizer create(BootstrapGitLocation location, Supplier<char[]> secret) {
        return create(location.credentialKind(), Objects.requireNonNullElse(location.credentialUsername(), ""), secret);
    }

    private static GitAuthorizer create(GitCredentialKind kind, String username, Supplier<char[]> secret) {
        if (kind == GitCredentialKind.NONE) return GitAuthorizer.none();
        return () -> {
            char[] value = secret.get();
            try {
                return new GitCredentials(kind, username, value);
            } finally {
                Arrays.fill(value, '\0');
            }
        };
    }
}
