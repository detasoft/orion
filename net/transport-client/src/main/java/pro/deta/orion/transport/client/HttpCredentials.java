package pro.deta.orion.transport.client;

import pro.deta.orion.lifecycle.state.TestOnly;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

public sealed class HttpCredentials extends Credentials permits GitHubCredentials {
    private final String username;
    private final boolean allowEmpty;

    HttpCredentials(String username, Source<char[]> source, boolean allowEmpty) {
        super(Objects.requireNonNull(source));
        this.username = username;
        this.allowEmpty = allowEmpty;
    }

    public static HttpCredentials basic(String username, char[] password) {
        return basic(username, new Owned(password, true));
    }

    public static HttpCredentials basic(String username, Source<char[]> password) {
        if (username.isBlank() || username.indexOf(':') >= 0 || username.indexOf('\n') >= 0
                || username.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid Basic authentication username");
        }
        return new HttpCredentials(username, password, true);
    }

    public static HttpCredentials token(char[] token) {
        return token(new Owned(token, false));
    }

    public static HttpCredentials token(Source<char[]> token) {
        return new HttpCredentials(null, token, false);
    }

    @Override
    public boolean supports(URI uri) {
        return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getUserInfo() == null;
    }

    public final HttpRequest.Builder request(URI uri) throws IOException {
        validate(uri);
        return HttpRequest.newBuilder(uri).header("Authorization", authorization());
    }

    private String authorization() throws IOException {
        char[] secret = copyCharacters(allowEmpty);
        try {
            if (username == null) return "Bearer " + new String(secret);
            char[] combined = new char[username.length() + secret.length + 1];
            try {
                username.getChars(0, username.length(), combined, 0);
                combined[username.length()] = ':';
                System.arraycopy(secret, 0, combined, username.length() + 1, secret.length);
                return basicAuthorization(StandardCharsets.UTF_8.encode(CharBuffer.wrap(combined)));
            } finally {
                Arrays.fill(combined, '\0');
            }
        } finally {
            Arrays.fill(secret, '\0');
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HttpCredentials that && super.equals(that) && Objects.equals(username, that.username);
    }

    @Override
    public int hashCode() { return Objects.hash(super.hashCode(), username); }

    @TestOnly
    static String basicAuthorization(ByteBuffer utf8) {
        ByteBuffer encoded = null;
        try {
            encoded = Base64.getEncoder().encode(utf8);
            return "Basic " + new String(encoded.array(), StandardCharsets.US_ASCII);
        } finally {
            Arrays.fill(utf8.array(), (byte) 0);
            if (encoded != null) {
                Arrays.fill(encoded.array(), (byte) 0);
            }
        }
    }
}
