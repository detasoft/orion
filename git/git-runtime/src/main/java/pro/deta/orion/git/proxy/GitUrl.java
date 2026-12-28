package pro.deta.orion.git.proxy;

import pro.deta.orion.schema.orion.v2.GitProxyBinding;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Set;

record GitUrl(URI remoteUri, String refName) {
    private static final Set<String> SCHEMES = Set.of("git+ssh", "git+http", "git+https", "git+file");

    GitUrl {
        remoteUri = "file".equalsIgnoreCase(remoteUri.getScheme())
                ? remoteUri.normalize() : GitProxyBinding.canonicalUpstream(remoteUri);
        refName = GitProxyBinding.canonicalRef(refName);
    }

    static URI parseUri(String value) {
        try {
            return URI.create(value);
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("Invalid remote Git bootstrap URI");
        }
    }

    static boolean isRemote(URI uri) {
        return uri.getScheme() != null && SCHEMES.contains(uri.getScheme().toLowerCase(Locale.ROOT));
    }

    static GitUrl proxy(URI uri) {
        if (!"proxy".equalsIgnoreCase(uri.getScheme()) || uri.getRawAuthority() == null
                || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Invalid Git proxy URI");
        }
        URI source = parseUri(uri.getRawSchemeSpecificPart().substring(2));
        if (!isRemote(source)) throw new IllegalArgumentException("Unsupported Git proxy scheme");
        return parse(source, "refs/heads/main");
    }

    static GitUrl parse(URI source, String defaultRef) {
        if (source.getRawFragment() != null) {
            throw new IllegalArgumentException("Remote Git bootstrap URI must not contain a fragment");
        }
        String scheme = source.getScheme().substring("git+".length()).toLowerCase(Locale.ROOT);
        String raw = source.getRawSchemeSpecificPart();
        int query = raw.indexOf('?');
        URI remote = parseUri(scheme + ":" + (query < 0 ? raw : raw.substring(0, query)));
        return new GitUrl(remote, selectedRef(source.getRawQuery(), defaultRef));
    }

    private static String selectedRef(String query, String defaultRef) {
        if (query == null || query.isBlank()) return defaultRef;
        String ref = null;
        String branch = null;
        for (String part : query.split("&")) {
            int separator = part.indexOf('=');
            String key = separator < 0 ? part : part.substring(0, separator);
            String value = separator < 0 ? ""
                    : URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8);
            switch (URLDecoder.decode(key, StandardCharsets.UTF_8)) {
                case "ref" -> ref = value;
                case "branch" -> branch = value;
                default -> throw new IllegalArgumentException(
                        "Remote Git bootstrap URI contains unsupported parameters");
            }
        }
        if (ref != null && !ref.isBlank()) return ref;
        return branch != null && !branch.isBlank() ? branch : defaultRef;
    }
}
