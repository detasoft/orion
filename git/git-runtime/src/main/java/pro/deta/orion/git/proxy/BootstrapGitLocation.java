package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.util.ResourceLocation;
import pro.deta.orion.util.ResourceScheme;

import java.io.IOException;
import java.nio.file.Path;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

record BootstrapGitLocation(
        URI remoteUri,
        String refName,
        GitCredentialKind credentialKind,
        String credentialReference,
        String credentialUsername,
        GitHubApp githubApp,
        Set<String> knownHosts,
        String proxyName) {
    static final String CACHE_PREFIX = "bootstrap/proxy-";
    private static final String PREFIX = "git+";
    private static final Set<String> REMOTE_SCHEMES = Set.of(
            "git+ssh", "git+http", "git+https", "git+file");
    private static final Set<String> ALLOWED_PARAMETERS = Set.of("ref", "branch");

    BootstrapGitLocation {
        Objects.requireNonNull(remoteUri, "remoteUri");
        Objects.requireNonNull(refName, "refName");
        Objects.requireNonNull(credentialKind, "credentialKind");
        Objects.requireNonNull(proxyName, "proxyName");
        knownHosts = GitProxyBinding.canonicalKnownHosts(knownHosts);
    }

    boolean isBindingCompatibleWith(BootstrapGitLocation other) {
        return other != null
                && canonicalIdentity(remoteUri).equals(canonicalIdentity(other.remoteUri))
                && refName.equals(other.refName)
                && credentialKind == other.credentialKind
                && Objects.equals(credentialReference, other.credentialReference)
                && Objects.equals(credentialUsername, other.credentialUsername)
                && Objects.equals(githubApp, other.githubApp)
                && Objects.equals(knownHosts, other.knownHosts);
    }

    static boolean isRemote(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        int separator = value.indexOf(':');
        return separator > 0
                && REMOTE_SCHEMES.contains(value.substring(0, separator).toLowerCase(Locale.ROOT));
    }

    static BootstrapGitLocation resolve(
            boolean configuration, BootstrapSourceConfig source, boolean allowMissing) {
        String location = source.getLocation();
        if (isRemote(location)) return parse(source);
        if (!configuration) return null;

        ResourceLocation parsed = ResourceLocation.parse(location, "Configuration repository");
        if (!(parsed.scheme() instanceof ResourceScheme.File
                || parsed.scheme() instanceof ResourceScheme.Empty)) {
            return null;
        }
        if (parsed.uri().getRawAuthority() != null || parsed.uri().getRawQuery() != null
                || parsed.uri().getRawFragment() != null) {
            throw new IllegalArgumentException("Configuration location must contain only a repository path");
        }
        Path directory = Path.of(parsed.pathOrSchemeSpecificPart("Configuration repository path is required"))
                .toAbsolutePath().normalize();
        try {
            GitFileClientTransport.openOrInitialize(directory, allowMissing);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot initialize external configuration repository", failure);
        }
        return parse("git+" + directory.toUri(), source);
    }

    static BootstrapGitLocation proxy(String url, Set<String> knownHosts) {
        String prefix = "proxy://";
        if (!url.startsWith(prefix)) throw new IllegalArgumentException("Expected a proxy:// URL");
        URI source = remoteSource(url.substring(prefix.length()));
        URI remote = transportUri(source, source.getScheme().substring(PREFIX.length()));
        String ref = selectedRef(source, "refs/heads/main");
        if ("ssh".equals(remote.getScheme()) && knownHosts.isEmpty()) {
            throw new IllegalArgumentException("SSH requires a trusted host key");
        }
        if (!"ssh".equals(remote.getScheme()) && !knownHosts.isEmpty()) {
            throw new IllegalArgumentException("Remote Git trusted host keys require SSH");
        }
        return new BootstrapGitLocation(remote, ref, GitCredentialKind.NONE, null, null, null, knownHosts,
                cacheName(remote, ref, ""));
    }

    static BootstrapGitLocation parse(BootstrapSourceConfig config) {
        return parse(config.getLocation(), config);
    }

    private static URI remoteSource(String location) {
        URI source = parseUri(Objects.requireNonNull(location, "location"));
        if (source.getScheme() == null) throw new IllegalArgumentException("Remote Git scheme is required");
        String scheme = source.getScheme().toLowerCase(Locale.ROOT);
        if (!REMOTE_SCHEMES.contains(scheme)) {
            throw new IllegalArgumentException("Unsupported remote Git bootstrap scheme");
        }
        if (source.getRawFragment() != null) {
            throw new IllegalArgumentException("Remote Git bootstrap URI must not contain a fragment");
        }
        String userInfo = source.getUserInfo();
        boolean sshUsername = "git+ssh".equals(scheme)
                && userInfo != null
                && !userInfo.isBlank()
                && !userInfo.contains(":");
        if (userInfo != null && !sshUsername) {
            throw new IllegalArgumentException("Remote Git bootstrap URI must not contain credentials");
        }
        return source;
    }

    private static String selectedRef(URI source, String defaultRef) {
        Map<String, String> parameters = query(source);
        if (!ALLOWED_PARAMETERS.containsAll(parameters.keySet())) {
            throw new IllegalArgumentException("Remote Git bootstrap URI contains unsupported parameters");
        }
        return refName(firstNonBlank(parameters.get("ref"), parameters.get("branch"), defaultRef));
    }

    private static BootstrapGitLocation parse(String location, BootstrapSourceConfig config) {
        URI source = remoteSource(location);
        String scheme = source.getScheme().toLowerCase(Locale.ROOT);
        String refName = selectedRef(source, config.selectedRef());
        Map<String, String> auth = Objects.requireNonNull(config.getAuth(), "auth");
        boolean fileTransport = "git+file".equals(scheme);
        String type = auth.get("type");
        GitHubApp githubApp = null;
        GitCredentialKind credentialKind;
        String credential;
        String credentialUsername;
        if ("github-app".equals(type)) {
            githubApp = parseGitHubApp(source, auth);
            credentialKind = GitCredentialKind.PASSWORD;
            credential = null;
            credentialUsername = GitHubApp.USERNAME;
        } else {
            if (type != null && !(("https".equals(type) || "ssh".equals(type))
                    && scheme.equals(PREFIX + type))) {
                throw new IllegalArgumentException("Remote Git auth type does not match transport");
            }
            credentialKind = parseCredentialKind(auth.get("credentialKind"), fileTransport);
            credentialKind.requireTransport(scheme.substring(PREFIX.length()));
            credential = credentialKind == GitCredentialKind.NONE
                    ? absentCredential(auth.get("credential"))
                    : externalReference(auth.get("credential"), "Remote Git credential");
            credentialUsername = credentialUsername(auth, credentialKind, scheme);
        }
        URI remote = transportUri(source, scheme.substring(PREFIX.length()));
        String configuredKeys = auth.get("knownHosts");
        Set<String> knownHosts = configuredKeys == null || configuredKeys.isBlank() ? Set.of()
                : GitProxyBinding.canonicalKnownHosts(Arrays.asList(configuredKeys.strip().split("\\R")));
        if (!knownHosts.isEmpty() && !"ssh".equals(remote.getScheme())) {
            throw new IllegalArgumentException("Remote Git trusted host keys require SSH");
        }
        return new BootstrapGitLocation(
                remote,
                refName,
                credentialKind,
                credential,
                credentialUsername,
                githubApp,
                knownHosts,
                cacheName(remote, refName, "yaml-"));
    }

    private static GitHubApp parseGitHubApp(URI source, Map<String, String> auth) {
        if (!"git+https".equalsIgnoreCase(source.getScheme()) || !"github.com".equalsIgnoreCase(source.getHost())
                || (source.getPort() != -1 && source.getPort() != 443)) {
            throw new IllegalArgumentException("GitHub App requires HTTPS on github.com");
        }
        if (!auth.keySet().equals(Set.of("type", "appId", "installationId", "privateKey"))) {
            throw new IllegalArgumentException("GitHub App requires only type, appId, installationId and privateKey");
        }
        try {
            return new GitHubApp(Long.parseLong(auth.get("appId")),
                    Long.parseLong(auth.get("installationId")),
                    externalReference(auth.get("privateKey"), "GitHub App private key"));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid GitHub App identifiers");
        }
    }

    static BootstrapGitLocation persistent(GitProxyBinding binding, OrionDocument.SystemConfiguration system) {
        return new BootstrapGitLocation(binding.upstream(system), binding.ref(), binding.credentialKind(system),
                binding.secret(system).orElse(null), binding.username(system).orElse(null),
                null, binding.knownHosts(system),
                cacheName(binding.upstream(system), binding.ref(), ""));
    }

    private static String cacheName(URI upstream, String ref, String prefix) {
        return CACHE_PREFIX + prefix + sha256(canonicalIdentity(upstream) + "#" + ref);
    }

    private static String canonicalIdentity(URI remote) {
        return GitProxyBinding.canonicalUpstream(remote).toASCIIString();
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

    private static String absentCredential(String value) {
        if (value != null && !value.isBlank()) {
            throw new IllegalArgumentException("Remote Git credential kind does not match transport");
        }
        return null;
    }

    private static String credentialUsername(
            Map<String, String> auth,
            GitCredentialKind credentialKind,
            String scheme) {
        String username = auth.get("credentialUsername");
        if (credentialKind == GitCredentialKind.PASSWORD && !"git+ssh".equals(scheme)) {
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
        return null;
    }

    private static URI parseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid remote Git bootstrap URI");
        }
    }

    private static URI transportUri(URI source, String scheme) {
        String value = source.toASCIIString();
        int end = value.length();
        int query = value.indexOf('?');
        if (query >= 0) {
            end = query;
        }
        int fragment = value.indexOf('#');
        if (fragment >= 0) {
            end = Math.min(end, fragment);
        }
        return URI.create(
                scheme.toLowerCase(Locale.ROOT)
                        + value.substring(value.indexOf(':'), end));
    }

    private static String externalReference(String value, String name) {
        if (value == null || !(value.startsWith("env:") || value.startsWith("file:"))) {
            throw new IllegalArgumentException(name + " must use env: or file:");
        }
        return value;
    }

    private static String refName(String selectedRef) {
        try {
            return GitProxyBinding.canonicalRef(selectedRef);
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Remote Git bootstrap ref must be a full Git ref name");
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        throw new IllegalArgumentException("Remote Git bootstrap ref must not be empty");
    }

    private static Map<String, String> query(URI source) {
        String rawQuery = source.getRawQuery();
        if (rawQuery == null || rawQuery.isBlank()) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (String part : rawQuery.split("&")) {
            int separator = part.indexOf('=');
            String key = separator < 0 ? part : part.substring(0, separator);
            String value = separator < 0 ? "" : part.substring(separator + 1);
            values.put(decode(key), decode(value));
        }
        return Map.copyOf(values);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 is unavailable");
        }
    }
}
