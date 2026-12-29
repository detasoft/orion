package pro.deta.orion.bootstrap.config.location;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The one parser for S3 auth maps. Unknown keys are rejected; without any credential key the AWS default chain
 * applies. Secrets must be env: or file: references, and error messages never echo values.
 */
public record S3Auth(String region, boolean pathStyleAccess, Optional<AwsCredentialsProvider> credentials,
        String endpoint) {
    public S3Auth(String region) {
        this(region, false, Optional.empty(), null);
    }

    public S3Auth(String region, String accessKey, String secretKey) {
        this(region, accessKey, secretKey, null);
    }

    public S3Auth(String region, String accessKey, String secretKey, String endpoint) {
        this(region, false, Optional.of(
                StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey))), endpoint);
    }

    private static final Set<String> KEYS =
            Set.of("region", "pathStyleAccess", "accessKeyId", "secretAccessKey", "sessionToken");

    public boolean supports(URI uri) {
        return "s3".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
    }

    public static S3Auth parse(Map<String, String> auth, Map<String, String> environment, String endpoint) {
        for (String key : auth.keySet()) {
            if (!KEYS.contains(key)) throw new IllegalArgumentException("Unknown S3 auth key: " + key);
        }
        String pathStyle = auth.getOrDefault("pathStyleAccess", "false");
        if (!"true".equalsIgnoreCase(pathStyle) && !"false".equalsIgnoreCase(pathStyle)) {
            throw new IllegalArgumentException("S3 pathStyleAccess must be true or false");
        }
        return new S3Auth(auth.getOrDefault("region", "us-east-1"), Boolean.parseBoolean(pathStyle),
                credentials(auth, environment), endpoint);
    }

    private static Optional<AwsCredentialsProvider> credentials(
            Map<String, String> auth, Map<String, String> environment) {
        if (!auth.containsKey("accessKeyId") && !auth.containsKey("secretAccessKey")
                && !auth.containsKey("sessionToken")) {
            return Optional.empty();
        }
        String accessKey = auth.get("accessKeyId");
        if (accessKey == null || accessKey.isBlank()) {
            throw new IllegalArgumentException("S3 accessKeyId must not be blank");
        }
        String secret = secret(auth.get("secretAccessKey"), environment);
        return Optional.of(StaticCredentialsProvider.create(auth.containsKey("sessionToken")
                ? AwsSessionCredentials.create(accessKey, secret, secret(auth.get("sessionToken"), environment))
                : AwsBasicCredentials.create(accessKey, secret)));
    }

    private static String secret(String reference, Map<String, String> environment) {
        String value;
        if (reference != null && reference.startsWith("env:")) {
            value = environment.get(reference.substring(4));
        } else if (reference != null && reference.startsWith("file:")) {
            try {
                URI location = URI.create(reference);
                Path path = location.isOpaque() ? Path.of(location.getSchemeSpecificPart()) : Path.of(location);
                value = Files.readString(path, StandardCharsets.UTF_8).trim();
            } catch (IOException | IllegalArgumentException failure) {
                throw new IllegalArgumentException("Cannot read S3 credential file");
            }
        } else {
            throw new IllegalArgumentException("S3 secrets must use env: or file: references");
        }
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("S3 secret is missing or blank");
        }
        return value;
    }
}
