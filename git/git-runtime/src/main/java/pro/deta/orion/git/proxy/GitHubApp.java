package pro.deta.orion.git.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/** GitHub.com installation credentials for a single Git operation. */
record GitHubApp(long appId, long installationId, String privateKey) {
    static final String USERNAME = "x-access-token";
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final GitClientOptions OPTIONS = GitClientOptions.defaults();

    GitHubApp {
        if (appId <= 0 || installationId <= 0) {
            throw new IllegalArgumentException("GitHub App requires positive appId and installationId");
        }
    }

    GitAuthorizer authorizer(BootstrapSecretResolver secrets) {
        return () -> authorize(secrets, URI.create("https://api.github.com"));
    }

    GitCredentials authorize(BootstrapSecretResolver secrets, URI api)
            throws IOException, GeneralSecurityException, InterruptedException {
        URI endpoint = api.resolve("/app/installations/" + installationId + "/access_tokens");
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(OPTIONS.readTimeout())
                .header("Accept", "application/vnd.github+json")
                .header("Authorization", "Bearer " + jwt(secrets))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(OPTIONS.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            byte[] body = response.body();
            try {
                if (response.statusCode() != 201) {
                    throw new IOException("GitHub App token request failed with HTTP " + response.statusCode());
                }
                return credentials(body);
            } finally {
                Arrays.fill(body, (byte) 0);
            }
        }
    }

    private static GitCredentials credentials(byte[] body) throws IOException {
        JsonNode token;
        try {
            token = new ObjectMapper().readTree(body).path("token");
        } catch (IOException invalid) {
            throw new IOException("Invalid GitHub App token response");
        }
        if (!token.isTextual() || token.textValue().isBlank()) {
            throw new IOException("Missing GitHub App installation token");
        }
        char[] value = token.textValue().toCharArray();
        try {
            return new GitCredentials(GitCredentialKind.PASSWORD, USERNAME, value);
        } finally {
            Arrays.fill(value, '\0');
        }
    }

    private String jwt(BootstrapSecretResolver secrets) throws GeneralSecurityException {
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
