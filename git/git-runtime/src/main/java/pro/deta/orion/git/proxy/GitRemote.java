package pro.deta.orion.git.proxy;

import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.client.GitFileClientTransport;
import pro.deta.orion.lifecycle.state.TestOnly;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrionDocument;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

record GitRemote(URI remoteUri, String refName) {
    private static final String CACHE_PREFIX = "bootstrap/proxy-";
    private static final String PREFIX = "git+";
    private static final Set<String> REMOTE_SCHEMES = Set.of(
            "git+ssh", "git+http", "git+https", "git+file");
    private static final Set<String> ALLOWED_PARAMETERS = Set.of("ref", "branch");

    GitRemote {
        remoteUri = GitProxyBinding.canonicalUpstream(remoteUri);
        refName = refName(refName);
    }

    static GitRemote resolve(boolean configuration, BootstrapSourceConfig source,
            boolean allowMissing, Path baseDir, URI location) {
        String scheme = location.getScheme();
        if (scheme != null && REMOTE_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT))) {
            return parse(location, source.selectedRef());
        }
        if (!configuration || scheme != null && !"file".equalsIgnoreCase(scheme)) return null;
        if (location.getRawAuthority() != null || location.getRawQuery() != null
                || location.getRawFragment() != null) {
            throw new IllegalArgumentException("Configuration file location must contain only a local repository path");
        }
        String path = location.isOpaque() ? location.getSchemeSpecificPart() : location.getPath();
        if (path == null || path.isBlank()) throw new IllegalArgumentException("Configuration path is required");
        Path directory = baseDir.resolve(path).normalize();
        try {
            GitFileClientTransport.openOrInitialize(directory, allowMissing);
        } catch (IOException failure) {
            throw new IllegalStateException("Cannot initialize external configuration repository", failure);
        }
        return new GitRemote(directory.toUri(), source.selectedRef());
    }

    static GitRemote proxy(URI url) {
        String nested = url.getRawSchemeSpecificPart();
        if (!"proxy".equalsIgnoreCase(url.getScheme()) || url.getRawAuthority() == null
                || url.getRawFragment() != null) {
            throw new IllegalArgumentException("Invalid Git proxy URI");
        }
        return parse(parseUri(nested.substring(2)), "refs/heads/main");
    }

    @TestOnly
    static GitRemote parse(BootstrapSourceConfig config) {
        return parse(parseUri(config.getLocation()), config.selectedRef());
    }

    private static GitRemote parse(URI source, String defaultRef) {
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
        Map<String, String> parameters = query(source);
        if (!ALLOWED_PARAMETERS.containsAll(parameters.keySet())) {
            throw new IllegalArgumentException("Remote Git bootstrap URI contains unsupported parameters");
        }
        String ref = firstNonBlank(parameters.get("ref"), parameters.get("branch"), defaultRef);
        String raw = source.getRawSchemeSpecificPart();
        int query = raw.indexOf('?');
        String path = query < 0 ? raw : raw.substring(0, query);
        URI remote = URI.create(scheme.substring(PREFIX.length()) + ":" + path);
        return new GitRemote(remote, ref);
    }

    static GitRemote persistent(GitProxyBinding binding, OrionDocument.SystemConfiguration system) {
        return new GitRemote(binding.upstream(system), binding.ref());
    }

    String proxyName() {
        return cacheName("");
    }

    String yamlProxyName() {
        return cacheName("yaml-");
    }

    private String cacheName(String prefix) {
        return CACHE_PREFIX + prefix + sha256(remoteUri.toASCIIString() + "#" + refName);
    }

    static URI parseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid remote Git bootstrap URI");
        }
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
