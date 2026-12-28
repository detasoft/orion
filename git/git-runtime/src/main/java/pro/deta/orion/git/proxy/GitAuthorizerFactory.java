package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.keymaterial.KeyMaterialEntry;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;

import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

final class GitAuthorizerFactory {
    static final GitAuthorizer NONE = GitCredentials::none;

    private GitAuthorizerFactory() {}

    static GitAuthorizer bootstrap(GitRemote remote, BootstrapSourceConfig config,
            BootstrapSecretResolver resolver) {
        URI uri = remote.remoteUri();
        String scheme = uri.getScheme();
        Map<String, String> auth = config.getAuth();
        String type = auth.get("type");
        if ("github-app".equals(type)) return parseGitHubApp(uri, auth, resolver);
        if (type != null && !(("https".equals(type) || "ssh".equals(type)) && scheme.equals(type))) {
            throw new IllegalArgumentException("Remote Git auth type does not match transport");
        }
        GitCredentialKind kind = parseCredentialKind(auth.get("credentialKind"), "file".equals(scheme));
        kind.requireTransport(scheme);
        String reference = auth.get("credential");
        String username = credentialUsername(auth, kind, scheme);
        String configuredKeys = auth.get("knownHosts");
        Set<String> knownHosts = configuredKeys == null || configuredKeys.isBlank() ? Set.of()
                : GitProxyBinding.canonicalKnownHosts(Arrays.asList(configuredKeys.strip().split("\\R")));
        if (!knownHosts.isEmpty() && !"ssh".equals(scheme)) {
            throw new IllegalArgumentException("Remote Git trusted host keys require SSH");
        }
        if (kind == GitCredentialKind.NONE) {
            if (reference != null && !reference.isBlank()) {
                throw new IllegalArgumentException("Remote Git credential kind does not match transport");
            }
            return NONE;
        }
        return new SecretAuthorizer(kind, username,
                new ReferencedSecret(resolver, externalReference(reference, "Remote Git credential")), knownHosts);
    }

    static GitAuthorizer persistent(GitProxyBinding binding, OrionDocument.SystemConfiguration system,
            Supplier<char[]> secret) {
        GitCredentialKind kind = binding.credentialKind(system);
        if (kind == GitCredentialKind.NONE) return GitAuthorizer.none();
        return new SecretAuthorizer(kind, binding.username(system).orElse(""), secret, binding.knownHosts(system));
    }

    static GitAuthorizer token(BootstrapSecretResolver resolver, String reference) {
        return new SecretAuthorizer(GitCredentialKind.TOKEN, "",
                new ReferencedSecret(resolver, reference), Set.of());
    }

    static GitAuthorizer ssh(GitCredentialKind kind, Map<String, String> environment, String reference,
            Set<String> knownHosts) {
        BootstrapSecretResolver resolver = new BootstrapSecretResolver(environment);
        return new SecretAuthorizer(kind, "", new ReferencedSecret(resolver, reference), trustedKeys(knownHosts));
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

    private record ReferencedSecret(BootstrapSecretResolver resolver, String reference) implements Supplier<char[]> {
        @Override
        public char[] get() {
            try (BootstrapSecret secret = resolver.resolve("Remote Git credential", reference)) {
                return secret.copy();
            }
        }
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

    private static GitHubApp parseGitHubApp(URI source, Map<String, String> auth, BootstrapSecretResolver resolver) {
        if (!"https".equalsIgnoreCase(source.getScheme()) || !"github.com".equalsIgnoreCase(source.getHost())
                || (source.getPort() != -1 && source.getPort() != 443)) {
            throw new IllegalArgumentException("GitHub App requires HTTPS on github.com");
        }
        if (!auth.keySet().equals(Set.of("type", "appId", "installationId", "privateKey"))) {
            throw new IllegalArgumentException("GitHub App requires only type, appId, installationId and privateKey");
        }
        try {
            return new GitHubApp(Long.parseLong(auth.get("appId")),
                    Long.parseLong(auth.get("installationId")),
                    externalReference(auth.get("privateKey"), "GitHub App private key"), resolver);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid GitHub App identifiers");
        }
    }

    private static GitCredentialKind parseCredentialKind(String value, boolean fileTransport) {
        if (value == null || value.isBlank()) {
            if (fileTransport) {
                return GitCredentialKind.NONE;
            }
            throw new IllegalArgumentException("Remote Git credential kind must be configured");
        }
        try {
            return GitCredentialKind.valueOf(value.replace('-', '_').toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Unsupported remote Git credential kind");
        }
    }

    private static String credentialUsername(
            Map<String, String> auth,
            GitCredentialKind credentialKind,
            String scheme) {
        String username = auth.get("credentialUsername");
        if (credentialKind == GitCredentialKind.PASSWORD && !"ssh".equals(scheme)) {
            if (username == null || username.isBlank()) {
                throw new IllegalArgumentException("Remote Git basic credential username must be configured");
            }
            if (username.indexOf(':') >= 0
                    || username.indexOf('\n') >= 0
                    || username.indexOf('\r') >= 0) {
                throw new IllegalArgumentException("Remote Git basic credential username is invalid");
            }
            return username;
        }
        if (username != null && !username.isBlank()) {
            throw new IllegalArgumentException("Remote Git credential username does not match credential kind");
        }
        return "";
    }

    private static String externalReference(String value, String name) {
        if (value == null || !(value.startsWith("env:") || value.startsWith("file:"))) {
            throw new IllegalArgumentException(name + " must use env: or file:");
        }
        return value;
    }
}
