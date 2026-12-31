package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.GitHubAppCredentials;
import pro.deta.orion.transport.client.HttpTransport;
import pro.deta.orion.transport.client.TransportOptions;
import pro.deta.orion.transport.client.Transports;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.keymaterial.OrionKeyMaterial;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/** GitHub.com installation token source, called once per Git connection. */
record GitHubApp(long appId, long installationId, String privateKey,
        BootstrapSecretResolver secrets) implements Credentials.Source<char[]> {
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final GitClientOptions OPTIONS = GitClientOptions.defaults();

    GitHubApp {
        if (appId <= 0 || installationId <= 0) {
            throw new IllegalArgumentException("GitHub App requires positive appId and installationId");
        }
    }

    GitHubAppCredentials credentials() {
        return new GitHubAppCredentials(this);
    }

    @Override
    public char[] get() throws Exception {
        return token(URI.create("https://api.github.com"));
    }

    char[] token(URI api)
            throws IOException, GeneralSecurityException, InterruptedException {
        URI endpoint = api.resolve("/app/installations/" + installationId + "/access_tokens");
        try (HttpTransport http = (HttpTransport) Transports.open(endpoint, Credentials.none(),
                new TransportOptions(OPTIONS.connectTimeout(), OPTIONS.connectTimeout()))) {
            HttpRequest request = http.request()
                    .timeout(OPTIONS.readTimeout())
                    .header("Accept", "application/vnd.github+json")
                    .header("Authorization", "Bearer " + jwt())
                    .POST(HttpRequest.BodyPublishers.noBody()).build();
            HttpResponse<byte[]> response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = response.body();
            try {
                if (response.statusCode() != 201) {
                    throw new IOException("GitHub App token request failed with HTTP " + response.statusCode());
                }
                return token(body);
            } finally {
                Arrays.fill(body, (byte) 0);
            }
        }
    }

    private static char[] token(byte[] body) throws IOException {
        JsonNode token;
        try {
            token = new ObjectMapper().readTree(body).path("token");
        } catch (IOException invalid) {
            throw new IOException("Invalid GitHub App token response");
        }
        if (!token.isTextual() || token.textValue().isBlank()) {
            throw new IOException("Missing GitHub App installation token");
        }
        return token.textValue().toCharArray();
    }

    private String jwt() throws GeneralSecurityException {
        long now = Instant.now().getEpochSecond();
        String claims = String.format(Locale.ROOT, "{\"iat\":%d,\"exp\":%d,\"iss\":\"%d\"}",
                now - 60, now + 540, appId);
        String input = encode("{\"alg\":\"RS256\",\"typ\":\"JWT\"}") + "." + encode(claims);
        Signature signature = Signature.getInstance("SHA256withRSA");
        try (BootstrapSecret secret = secrets.resolve("GitHub App private key", privateKey)) {
            char[] pem = secret.copy();
            try {
                signature.initSign(OrionKeyMaterial.readRsaPrivateKey(pem).getPrivate());
            } finally {
                Arrays.fill(pem, '\0');
            }
        }
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + BASE64.encodeToString(signature.sign());
    }

    private static String encode(String value) {
        return BASE64.encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
