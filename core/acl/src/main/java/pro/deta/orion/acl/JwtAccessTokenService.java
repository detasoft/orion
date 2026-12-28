package pro.deta.orion.acl;

import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.schema.orion.v2.OrganizationId;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.util.Base64;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static pro.deta.orion.OrionAccessControlService.MAX_TOKEN_EXPIRES_IN_SECONDS;

final class JwtAccessTokenService {
    private static final String HEADER_ALGORITHM = "RS256";
    private static final String JWT_TYPE = "JWT";
    private static final String ISSUER = "orion";
    private static final String AUDIENCE = "orion";
    private static final String ACCESS_PURPOSE = "orion-access";
    private static final String AUTHENTICATION_GENERATION_CLAIM = "orion_auth_generation";
    private static final int MAX_AUTHENTICATION_GENERATION_LENGTH = 128;
    private static final Base64.Encoder BASE64_URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder BASE64_URL_DECODER = Base64.getUrlDecoder();
    private static final Pattern STRING_CLAIM = Pattern.compile("\"%s\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*+)\"");
    private static final Pattern LONG_CLAIM = Pattern.compile("\"%s\"\\s*:\\s*(\\d+)");

    private final OrionKeyMaterial keyMaterial;
    private final KeyMaterialId signingKey;
    private final Clock clock;

    JwtAccessTokenService(OrionKeyMaterial keyMaterial, String signingAlias) {
        this(keyMaterial, signingAlias, Clock.systemUTC());
    }

    JwtAccessTokenService(OrionKeyMaterial keyMaterial, String signingAlias, Clock clock) {
        this.keyMaterial = Objects.requireNonNull(keyMaterial, "key material");
        this.signingKey = new KeyMaterialId(signingAlias, 0);
        this.clock = clock;
    }

    IssuedToken issue(
            String subject,
            long expiresInSeconds,
            String authenticationGeneration) throws GeneralSecurityException {
        return issue(subject, expiresInSeconds, authenticationGeneration, null);
    }

    IssuedToken issue(String subject, long expiresInSeconds, String authenticationGeneration,
            String organization) throws GeneralSecurityException {
        if (subject == null || subject.isBlank()) {
            throw new IllegalArgumentException("Token subject is required");
        }
        if (expiresInSeconds <= 0) {
            throw new IllegalArgumentException("Token expiration must be positive");
        }
        if (expiresInSeconds > MAX_TOKEN_EXPIRES_IN_SECONDS) {
            throw new IllegalArgumentException(
                    "Token expiration exceeds " + MAX_TOKEN_EXPIRES_IN_SECONDS + " seconds");
        }
        if (authenticationGeneration != null
                && (authenticationGeneration.isBlank()
                || authenticationGeneration.length() > MAX_AUTHENTICATION_GENERATION_LENGTH)) {
            throw new IllegalArgumentException("Authentication generation is invalid");
        }

        KeyMaterialId activeKey;
        try {
            activeKey = keyMaterial.resolve(signingKey);
        } catch (IllegalStateException unavailable) {
            throw new GeneralSecurityException("Cannot resolve JWT signing key", unavailable);
        }
        keyMaterial.require(activeKey, Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA);
        long issuedAt = clock.instant().getEpochSecond();
        long expiresAt = Math.addExact(issuedAt, expiresInSeconds);
        String tokenId = UUID.randomUUID().toString();
        String header = "{\"alg\":\"%s\",\"typ\":\"%s\",\"kid\":%s}".formatted(
                HEADER_ALGORITHM,
                JWT_TYPE,
                jsonString(keyId(activeKey)));
        String generationClaim = authenticationGeneration == null
                ? ""
                : ",\"%s\":%s".formatted(
                        AUTHENTICATION_GENERATION_CLAIM,
                        jsonString(authenticationGeneration));
        if (organization != null) {
            new OrganizationId(organization);
            generationClaim += ",\"orion_org\":" + jsonString(organization);
        }
        String payload = ("{\"iss\":\"%s\",\"aud\":\"%s\",\"sub\":%s,\"purpose\":\"%s\","
                + "\"jti\":%s,\"iat\":%d,\"nbf\":%d,\"exp\":%d%s}").formatted(
                ISSUER,
                AUDIENCE,
                jsonString(subject),
                ACCESS_PURPOSE,
                jsonString(tokenId),
                issuedAt,
                issuedAt,
                expiresAt,
                generationClaim);
        String signingInput = base64Url(header.getBytes(StandardCharsets.UTF_8))
                + "."
                + base64Url(payload.getBytes(StandardCharsets.UTF_8));
        byte[] signature = keyMaterial.sign(activeKey, signingInput.getBytes(StandardCharsets.US_ASCII));
        String token = signingInput + "." + base64Url(signature);
        return new IssuedToken(token, expiresAt);
    }

    VerificationResult verify(String token) {
        if (token == null || token.isBlank()) {
            return VerificationResult.failure("token is required");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank() || parts[2].isBlank()) {
            return VerificationResult.failure("invalid JWT format");
        }

        String header;
        String payload;
        byte[] signature;
        try {
            header = new String(BASE64_URL_DECODER.decode(parts[0]), StandardCharsets.UTF_8);
            payload = new String(BASE64_URL_DECODER.decode(parts[1]), StandardCharsets.UTF_8);
            signature = BASE64_URL_DECODER.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return VerificationResult.failure("invalid JWT encoding");
        }

        String algorithm = stringClaim(header, "alg");
        String keyId = stringClaim(header, "kid");
        if (!HEADER_ALGORITHM.equals(algorithm)) {
            return VerificationResult.failure("unsupported JWT algorithm");
        }
        if (keyId == null || keyId.isBlank()) {
            return VerificationResult.failure("JWT key id is required");
        }

        KeyMaterialId verificationKey = verificationKey(keyId);
        if (verificationKey == null) {
            return VerificationResult.failure("JWT signing key is unknown");
        }
        if (!verify(verificationKey, parts[0] + "." + parts[1], signature)) {
            return VerificationResult.failure("JWT signature is invalid");
        }

        String issuer = stringClaim(payload, "iss");
        if (!ISSUER.equals(issuer)) {
            return VerificationResult.failure("JWT issuer is invalid");
        }
        String audience = stringClaim(payload, "aud");
        if (!AUDIENCE.equals(audience)) {
            return VerificationResult.failure("JWT audience is invalid");
        }
        String purpose = stringClaim(payload, "purpose");
        if (!ACCESS_PURPOSE.equals(purpose)) {
            return VerificationResult.failure("JWT purpose is invalid");
        }
        String tokenId = stringClaim(payload, "jti");
        if (!isUuid(tokenId)) {
            return VerificationResult.failure("JWT token id is invalid");
        }
        String subject = stringClaim(payload, "sub");
        Long issuedAt = longClaim(payload, "iat");
        Long notBefore = longClaim(payload, "nbf");
        Long expiresAt = longClaim(payload, "exp");
        String authenticationGeneration = stringClaim(payload, AUTHENTICATION_GENERATION_CLAIM);
        if (subject == null || subject.isBlank()) {
            return VerificationResult.failure("JWT subject is required");
        }
        if (issuedAt == null) {
            return VerificationResult.failure("JWT issued-at is required");
        }
        if (notBefore == null) {
            return VerificationResult.failure("JWT not-before is required");
        }
        if (expiresAt == null) {
            return VerificationResult.failure("JWT expiration is required");
        }
        if (expiresAt < issuedAt || expiresAt - issuedAt > MAX_TOKEN_EXPIRES_IN_SECONDS) {
            return VerificationResult.failure(
                    "JWT lifetime exceeds " + MAX_TOKEN_EXPIRES_IN_SECONDS + " seconds");
        }
        if (expiresAt <= notBefore) {
            return VerificationResult.failure("JWT time range is invalid");
        }
        long now = clock.instant().getEpochSecond();
        if (issuedAt > now) {
            return VerificationResult.failure("JWT issued-at is in the future");
        }
        if (notBefore > now) {
            return VerificationResult.failure("JWT is not active");
        }
        if (expiresAt <= now) {
            return VerificationResult.failure("JWT is expired");
        }
        if (containsClaim(payload, AUTHENTICATION_GENERATION_CLAIM)
                && (authenticationGeneration == null
                || authenticationGeneration.isBlank()
                || authenticationGeneration.length() > MAX_AUTHENTICATION_GENERATION_LENGTH)) {
            return VerificationResult.failure("JWT authentication generation is invalid");
        }
        String organization = stringClaim(payload, "orion_org");
        if (containsClaim(payload, "orion_org")) {
            try {
                new OrganizationId(organization);
            } catch (RuntimeException invalid) {
                return VerificationResult.failure("JWT organization is invalid");
            }
        }
        return new VerificationResult.Success(subject, authenticationGeneration, tokenId, organization);
    }

    private boolean isUuid(String value) {
        if (value == null) {
            return false;
        }
        try {
            return UUID.fromString(value).toString().equals(value);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private KeyMaterialId verificationKey(String kid) {
        int separator = kid.lastIndexOf(':');
        if (separator <= 0) return null;
        try {
            long version = Long.parseLong(kid.substring(separator + 1));
            if (version <= 0) return null;
            KeyMaterialId id = new KeyMaterialId(kid.substring(0, separator), version);
            if (!keyId(id).equals(kid)) return null;
            keyMaterial.require(id, Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA);
            return id;
        } catch (IllegalArgumentException | GeneralSecurityException invalid) {
            return null;
        }
    }

    private static String keyId(KeyMaterialId descriptor) {
        return descriptor.alias() + ":" + descriptor.version();
    }

    private boolean verify(KeyMaterialId descriptor, String signingInput, byte[] signatureBytes) {
        try {
            return keyMaterial.verify(
                    descriptor,
                    signingInput.getBytes(StandardCharsets.US_ASCII),
                    signatureBytes);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private String base64Url(byte[] value) {
        return BASE64_URL_ENCODER.encodeToString(value);
    }

    private String jsonString(String value) {
        StringBuilder result = new StringBuilder(value.length() + 2);
        result.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> result.append("\\\"");
                case '\\' -> result.append("\\\\");
                case '\b' -> result.append("\\b");
                case '\f' -> result.append("\\f");
                case '\n' -> result.append("\\n");
                case '\r' -> result.append("\\r");
                case '\t' -> result.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        result.append("\\u%04x".formatted((int) ch));
                    } else {
                        result.append(ch);
                    }
                }
            }
        }
        result.append('"');
        return result.toString();
    }

    private String stringClaim(String json, String claim) {
        Pattern pattern = Pattern.compile(STRING_CLAIM.pattern().formatted(Pattern.quote(claim)));
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) {
            return null;
        }
        return unescapeJsonString(matcher.group(1));
    }

    private Long longClaim(String json, String claim) {
        Pattern pattern = Pattern.compile(LONG_CLAIM.pattern().formatted(Pattern.quote(claim)));
        Matcher matcher = pattern.matcher(json);
        if (!matcher.find()) {
            return null;
        }
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private boolean containsClaim(String json, String claim) {
        return Pattern.compile("\\\"%s\\\"\\s*:".formatted(Pattern.quote(claim)))
                .matcher(json)
                .find();
    }

    private String unescapeJsonString(String value) {
        StringBuilder result = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (ch != '\\') {
                result.append(ch);
                continue;
            }
            if (i + 1 >= value.length()) {
                return value;
            }
            char escaped = value.charAt(++i);
            switch (escaped) {
                case '"' -> result.append('"');
                case '\\' -> result.append('\\');
                case '/' -> result.append('/');
                case 'b' -> result.append('\b');
                case 'f' -> result.append('\f');
                case 'n' -> result.append('\n');
                case 'r' -> result.append('\r');
                case 't' -> result.append('\t');
                case 'u' -> {
                    if (i + 4 >= value.length()) {
                        return value;
                    }
                    String hex = value.substring(i + 1, i + 5);
                    try {
                        result.append((char) Integer.parseInt(hex, 16));
                    } catch (NumberFormatException e) {
                        return value;
                    }
                    i += 4;
                }
                default -> result.append(escaped);
            }
        }
        return result.toString();
    }

    record IssuedToken(String value, long expiresAtEpochSecond) {
        @Override
        public String toString() {
            return "IssuedToken[expiresAtEpochSecond=" + expiresAtEpochSecond + "]";
        }
    }

    sealed interface VerificationResult permits VerificationResult.Success, VerificationResult.Failure {
        record Success(
                String subject,
                String authenticationGeneration,
                String tokenId, String organization) implements VerificationResult {
        }

        record Failure(String reason) implements VerificationResult {
        }

        static VerificationResult failure(String reason) {
            return new Failure(reason);
        }
    }
}
