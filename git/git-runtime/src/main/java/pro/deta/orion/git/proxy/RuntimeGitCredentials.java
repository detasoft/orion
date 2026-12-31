package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.HttpCredentials;
import pro.deta.orion.transport.client.SshCredentials;
import pro.deta.orion.transport.client.Credentials.Source;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;

import java.net.URI;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Git credentials whose secrets are read from Orion sources on every connection. */
public final class RuntimeGitCredentials {
    private RuntimeGitCredentials() {}

    public static HttpCredentials token(Map<String, String> environment, String reference) {
        return HttpCredentials.token(new ReferencedSecret(new BootstrapSecretResolver(environment), reference));
    }

    public static SshCredentials sshKey(Map<String, String> environment, String reference, Set<String> knownHosts) {
        return SshCredentials.privateKey(
                new ReferencedSecret(new BootstrapSecretResolver(environment), reference), trustedKeys(knownHosts));
    }

    public static SshCredentials sshPassword(Map<String, String> environment, String reference,
            Set<String> knownHosts) {
        return SshCredentials.password(
                new ReferencedSecret(new BootstrapSecretResolver(environment), reference), trustedKeys(knownHosts));
    }

    static Credentials bootstrap(GitUrl remote, BootstrapSourceConfig config, BootstrapSecretResolver resolver) {
        URI uri = remote.remoteUri();
        String scheme = uri.getScheme();
        Map<String, String> auth = config.getAuth();
        String type = auth.get("type");
        if ("github-app".equals(type)) return parseGitHubApp(auth, resolver);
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
        if (kind == GitCredentialKind.NONE && reference != null && !reference.isBlank()) {
            throw new IllegalArgumentException("Remote Git credential kind does not match transport");
        }
        Source<char[]> secret = kind == GitCredentialKind.NONE ? null
                : new ReferencedSecret(resolver, externalReference(reference, "Remote Git credential"));
        return credentials(kind, scheme, username, secret, knownHosts);
    }

    static Credentials persistent(GitProxyBinding binding, OrionDocument.SystemConfiguration system,
            Source<char[]> secret) {
        return credentials(binding.credentialKind(system), binding.upstream(system).getScheme(),
                binding.username(system).orElse(""), secret, binding.knownHosts(system));
    }

    private static Credentials credentials(GitCredentialKind kind, String scheme, String username,
            Source<char[]> secret, Set<String> knownHosts) {
        boolean ssh = "ssh".equals(scheme);
        return switch (kind) {
            case NONE -> Credentials.none();
            case TOKEN -> HttpCredentials.token(secret);
            case PASSWORD -> ssh ? SshCredentials.password(secret, knownHosts)
                    : HttpCredentials.basic(username, secret);
            case PRIVATE_KEY -> SshCredentials.privateKey(secret, knownHosts);
        };
    }

    private static Set<String> trustedKeys(Set<String> knownHosts) {
        Set<String> keys = GitProxyBinding.canonicalKnownHosts(knownHosts);
        if (keys.isEmpty()) throw new IllegalArgumentException("SSH requires a trusted host key");
        return keys;
    }

    /** Compared by resolver identity and reference, never by the secret. */
    private record ReferencedSecret(BootstrapSecretResolver resolver, String reference) implements Source<char[]> {
        @Override
        public char[] get() {
            try (BootstrapSecret secret = resolver.resolve("Remote Git credential", reference)) {
                return secret.copy();
            }
        }
    }

    private static Credentials parseGitHubApp(Map<String, String> auth, BootstrapSecretResolver resolver) {
        if (!auth.keySet().equals(Set.of("type", "appId", "installationId", "privateKey"))) {
            throw new IllegalArgumentException("GitHub App requires only type, appId, installationId and privateKey");
        }
        try {
            return new GitHubApp(Long.parseLong(auth.get("appId")),
                    Long.parseLong(auth.get("installationId")),
                    externalReference(auth.get("privateKey"), "GitHub App private key"), resolver).credentials();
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
