package pro.deta.orion.transport.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import pro.deta.orion.acl.OrganizationAccounts;
import pro.deta.orion.acl.OrionAccessControlServiceImpl;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.config.OrionConfigurationConcurrentUpdateException;
import pro.deta.orion.util.OrionUtils;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.auth.TokenIssueResult;
import pro.deta.orion.auth.check.resource.ApplicationAdminResource;
import pro.deta.orion.auth.check.rule.ApplicationAccessRules;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.schema.orion.v2.OidcProvider;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.ConfigurationSecretContext;
import pro.deta.orion.keymaterial.ConfigurationSecretEnvelopeCodec;
import pro.deta.orion.util.ConfigurationContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Owns bounded login attempts and encrypted browser sessions. The in-process session cache has one writer;
 * account and invitation ownership remains in the ACL. Session files are restored on the first request.
 */
@Singleton
public final class OrionOidcRoute extends AbstractOrionHttpRoute {
    private static final String COOKIE = "__Host-orion-oidc";
    private static final String SESSION_COOKIE = "__Host-orion-session";
    private final Map<String, Session> sessions = new HashMap<>();
    private final Clock clock;
    private final Path sessionDirectory;
    private final OrionKeyMaterial keyMaterial;
    private final ConfigurationSecretEnvelopeCodec sessionCodec = new ConfigurationSecretEnvelopeCodec();
    private boolean sessionsLoaded;
    private final Map<String, Attempt> attempts = new HashMap<>();
    private final Map<String, Verified> verified = new HashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final OrganizationAccounts accounts;
    private final OrionAccessControlServiceImpl acl;
    private final OrionConfigurationEditor editor;
    private final ConfigurationSecrets secrets;
    private final ObjectMapper mapper;
    private final OidcClient client;

    @Inject
    public OrionOidcRoute(OrganizationAccounts accounts, OrionAccessControlServiceImpl acl, OrionConfigurationEditor editor,
            ConfigurationSecrets secrets, ObjectMapper mapper,
            ConfigurationContext configuration, OrionKeyMaterial keyMaterial) {
        this(accounts, acl, editor, secrets, mapper, Clock.systemUTC(),
                configuration.getBaseDir().resolve("oidc-sessions"), keyMaterial,
                new OidcClient(mapper, javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory()));
    }

    OrionOidcRoute(OrganizationAccounts accounts, OrionAccessControlServiceImpl acl, OrionConfigurationEditor editor,
            ConfigurationSecrets secrets, ObjectMapper mapper, Clock clock,
            Path sessionDirectory, OrionKeyMaterial keyMaterial, OidcClient client) {
        super("/api/auth/**", OrionHttpRouteDefinition.Method.GET, OrionHttpRouteDefinition.Method.POST);
        this.clock = clock;
        this.sessionDirectory = sessionDirectory;
        this.keyMaterial = keyMaterial;
        this.accounts = accounts;
        this.acl = acl;
        this.editor = editor;
        this.secrets = secrets;
        this.mapper = mapper;
        this.client = client;
    }

    @Override
    public void handle(OrionHttpExchange exchange) throws IOException {
        OrionHttpResponse response;
        try {
            HttpServletRequest request = exchange.request();
            response = switch (exchange.path()) {
                case "/api/auth/me" -> exchange.method() == OrionHttpRouteDefinition.Method.GET
                        ? me(request) : OrionHttpResponse.empty(405);
                case "/api/auth/providers" -> exchange.method() == OrionHttpRouteDefinition.Method.GET
                        ? providers(request) : OrionHttpResponse.empty(405);
                case "/api/auth/oidc/callback" -> exchange.method() == OrionHttpRouteDefinition.Method.GET
                        ? callback(request) : OrionHttpResponse.empty(405);
                case "/api/auth/oidc/start", "/api/auth/oidc/profile", "/api/auth/oidc/complete",
                        "/api/auth/oidc/refresh", "/api/auth/oidc/logout" -> {
                    if (exchange.method() != OrionHttpRouteDefinition.Method.POST) {
                        yield OrionHttpResponse.empty(405);
                    }
                    requireOrigin(request);
                    byte[] bytes = request.getInputStream().readNBytes(16385);
                    if (bytes.length > 16384) {
                        throw new IllegalArgumentException("Request is too large");
                    }
                    JsonNode body = mapper.readTree(bytes);
                    if (body == null || !body.isObject()) {
                        throw new IllegalArgumentException("JSON object is required");
                    }
                    yield switch (exchange.path()) {
                        case "/api/auth/oidc/start" -> start(body);
                        case "/api/auth/oidc/profile" -> profile(request, body);
                        case "/api/auth/oidc/refresh" -> refresh(request, body);
                        case "/api/auth/oidc/logout" -> logout(request);
                        default -> complete(request, body);
                    };
                }
                default -> OrionHttpResponse.empty(404);
            };
        } catch (OrionConfigurationConcurrentUpdateException conflict) {
            response = OrionHttpResponse.text(409, "Configuration changed. Please retry.");
        } catch (Exception failure) {
            response = OrionHttpResponse.text(400, "Sign-in is unavailable. Check your invitation or start again.");
        }
        exchange.send(response.withHeader("Cache-Control", "no-store").withHeader("Referrer-Policy", "no-referrer"));
    }

    private OrionHttpResponse me(HttpServletRequest request) {
        Object value = request.getAttribute(OrionAuthorizationFilter.SECURITY_CONTEXT_ATTRIBUTE);
        if (!(value instanceof SecurityContext context) || context.getUserIdentity().isAnonymous()) {
            return OrionHttpResponse.empty(401);
        }
        return OrionHttpResponse.ok(Map.of("userId", context.getUserIdentity().getUserId(),
                "organization", context.getUserIdentity().getOrganizationId().map(OrganizationId::value).orElse(""),
                "admin", ApplicationAccessRules.admin()
                        .evaluate(context, ApplicationAdminResource.applicationAdmin()).allowed()));
    }

    private OrionHttpResponse providers(HttpServletRequest request) {
        OrganizationId organization = organization(request.getParameter("scope"), request.getParameter("organization"));
        String invitation = request.getParameter("invitation");
        String selectedProvider = organization == null && invitation != null && !invitation.isEmpty()
                ? accounts.systemInvitation(invitation).provider() : null;
        List<String> providers = new ArrayList<>();
        for (OidcProvider provider : configuredProviders(organization)) {
            if (selectedProvider == null || selectedProvider.equals(provider.id())) providers.add(provider.id());
        }
        return OrionHttpResponse.ok(Map.of("providers", providers));
    }

    private OrionHttpResponse start(JsonNode body) throws Exception {
        OrganizationId organization = organization(body.path("scope").asText(null),
                body.has("organization") ? body.path("organization").asText() : null);
        OidcProvider provider = provider(organization, body.path("provider").asText());
        String invitation = body.path("invitation").asText("");
        if (!invitation.isEmpty()) {
            if (organization == null) {
                if (!accounts.systemInvitation(invitation).provider().equals(provider.id())) {
                    throw new IllegalArgumentException("Invitation provider does not match");
                }
            } else accounts.invitation(organization, invitation);
        }
        OidcClient.Metadata metadata = client.discover(provider);
        String state = randomToken();
        String browser = randomToken();
        Attempt attempt = new Attempt(organization, provider, metadata, invitation, browser,
                randomToken(), randomToken(), publicOrigin().resolve("/api/auth/oidc/callback"),
                clock.instant().plusSeconds(600).getEpochSecond(),
                organization == null ? systemProviderVersion(provider) : null);
        synchronized (this) {
            cleanup();
            if (attempts.size() + verified.size() >= 1024) {
                throw new IllegalStateException("Too many sign-in attempts");
            }
            attempts.put(state, attempt);
        }
        URI authorization = client.authorize(provider, metadata, attempt.callback(), state,
                attempt.nonce(), attempt.verifier());
        return OrionHttpResponse.ok(Map.of("url", authorization.toString()))
                .withHeader("Set-Cookie", cookie(browser, 600));
    }

    private OrionHttpResponse callback(HttpServletRequest request) throws Exception {
        Attempt attempt;
        synchronized (this) {
            cleanup();
            String state = request.getParameter("state");
            attempt = attempts.get(state);
            if (attempt == null || !attempt.browser().equals(browser(request))) {
                throw new IllegalArgumentException("Invalid login state");
            }
            attempts.remove(state);
        }
        requireCurrent(attempt);
        String code = request.getParameter("code");
        if (request.getParameter("error") != null || code == null || code.isBlank() || code.length() > 8192) {
            throw new IllegalArgumentException("Authorization code is required");
        }
        String issuer = request.getParameter("iss");
        if (issuer != null && !issuer.equals(attempt.provider().issuer().toString())) {
            throw new IllegalArgumentException("Authorization issuer mismatch");
        }
        char[] secret = attempt.organization() == null
                ? secrets.resolveSystem(editor.current().result()
                        .valueOrFailure("Cannot read configuration document"), attempt.provider().secret())
                : secrets.resolveOrganization(editor.current().result()
                        .valueOrFailure("Cannot read configuration document"), attempt.organization(),
                        attempt.provider().secret());
        OidcClient.Identity identity;
        try {
            identity = client.exchange(attempt.provider(), attempt.metadata(), attempt.callback(), code,
                    attempt.nonce(), attempt.verifier(), secret, attempt.expiresAt() - 600);
        } finally {
            Arrays.fill(secret, '\0');
        }
        requireCurrent(attempt);
        User linked = linkedUser(attempt.organization(),
                attempt.provider().issuer().toString(), identity.subject());
        if (attempt.organization() == null && !attempt.invitation().isEmpty()) {
            if (linked != null || !accounts.systemInvitation(attempt.invitation()).email().equals(identity.email())) {
                throw new IllegalArgumentException("Invitation does not match an unlinked account");
            }
        } else if (linked == null && (attempt.organization() == null || attempt.invitation().isEmpty()
                || !accounts.invitation(attempt.organization(), attempt.invitation()).email().equals(identity.email()))) {
            throw new IllegalArgumentException(attempt.organization() == null
                    ? "System OIDC account is unavailable" : "An invitation for this email is required");
        }
        String ticket = randomToken();
        synchronized (this) {
            cleanup();
            if (attempt.expiresAt() <= clock.instant().getEpochSecond() || verified.size() + attempts.size() >= 1024) {
                throw new IllegalArgumentException("Login expired");
            }
            verified.put(ticket, new Verified(attempt, identity));
        }
        return OrionHttpResponse.empty(303)
                .withHeader("Location", publicOrigin().resolve("/") + "#onboarding=" + ticket);
    }

    private synchronized OrionHttpResponse profile(HttpServletRequest request, JsonNode body) {
        Verified login = verified(request, body);
        User user = linkedUser(login.attempt().organization(),
                login.attempt().provider().issuer().toString(), login.identity().subject());
        return OrionHttpResponse.ok(Map.of("first", user == null ? login.identity().first() : safe(user.first()),
                "last", user == null ? login.identity().last() : safe(user.last()),
                "email", login.identity().email(), "setup", user == null));
    }

    private synchronized OrionHttpResponse complete(HttpServletRequest request, JsonNode body) {
        Verified login = verified(request, body);
        Attempt attempt = login.attempt();
        String previousSession = sessionKey(cookieValue(request, SESSION_COOKIE));
        if (sessions.size() >= 4096 && !sessions.containsKey(previousSession)) {
            return OrionHttpResponse.text(503, "Too many browser sessions. Try again later.");
        }
        String issuer = attempt.provider().issuer().toString();
        User linked = linkedUser(attempt.organization(), issuer, login.identity().subject());
        if (attempt.organization() == null && linked == null && attempt.invitation().isEmpty()) {
            throw new IllegalArgumentException("System account is unavailable");
        }
        if (attempt.organization() == null && linked != null && !attempt.invitation().isEmpty()) {
            throw new IllegalArgumentException("Account is already linked");
        }
        String userId;
        if (linked != null) {
            userId = linked.id();
        } else if (attempt.organization() == null) {
            userId = accounts.acceptSystem(attempt.invitation(), login.identity().email(), attempt.provider(),
                    login.identity().subject(), body.path("first").asText(), body.path("last").asText());
        } else {
            userId = accounts.accept(attempt.organization(), attempt.invitation(), login.identity().email(),
                    attempt.provider(), login.identity().subject(),
                    body.path("first").asText(), body.path("last").asText());
        }
        if (linked == null && !OrionUtils.waitForCondition(() -> {
            User active = linkedUser(attempt.organization(), issuer, login.identity().subject());
            return active != null && active.id().equals(userId);
        })) {
            throw new IllegalStateException("Account configuration was not activated");
        }
        long now = clock.instant().getEpochSecond();
        long authenticatedAt = attempt.provider().reauthenticationTimeoutSeconds() == 0 ? now
                : Math.min(now, login.identity().authenticatedAt());
        Session session = new Session(attempt.organization(), attempt.provider(), userId, login.identity().subject(),
                publicOrigin(), authenticatedAt, now, attempt.organization() == null
                        ? acl.systemOidcGeneration(userId, attempt.provider(), login.identity().subject()).orElseThrow()
                        : null);
        TokenIssueResult result = issueToken(session, now);
        if (!(result instanceof TokenIssueResult.Success token)) {
            throw new IllegalStateException("Account is unavailable");
        }
        verified.remove(body.path("ticket").asText());
        String sessionToken = randomToken();
        removeSession(previousSession);
        saveSession(sessionKey(sessionToken), session);
        return tokenResponse(token, session)
                .withHeader("Set-Cookie", sessionCookie(sessionToken, session.expiresAt() - now));
    }

    private synchronized OrionHttpResponse refresh(HttpServletRequest request, JsonNode body) {
        cleanup();
        String key = sessionKey(cookieValue(request, SESSION_COOKIE));
        Session session = sessions.get(key);
        if (session == null) return expiredSession();
        if ((body.has("organization")
                && !Optional.ofNullable(session.organization()).map(OrganizationId::value).orElse("")
                        .equals(body.path("organization").asText()))
                || (body.has("scope") && !body.path("scope").asText()
                        .equals(session.organization() == null ? "system" : "organization"))
                || (body.has("userId") && !session.userId().equals(body.path("userId").asText()))) {
            return OrionHttpResponse.empty(401);
        }
        try {
            if (!current(session)) {
                removeSession(key);
                return expiredSession();
            }
        } catch (IllegalArgumentException unavailable) {
            removeSession(key);
            return expiredSession();
        }
        long now = clock.instant().getEpochSecond();
        TokenIssueResult result = issueToken(session, now);
        if (!(result instanceof TokenIssueResult.Success token)) {
            removeSession(key);
            return expiredSession();
        }
        return tokenResponse(token, session)
                .withHeader("Set-Cookie", sessionCookie(cookieValue(request, SESSION_COOKIE), session.expiresAt() - now));
    }

    private TokenIssueResult issueToken(Session session, long now) {
        if (session.organization() == null) {
            if (!current(session)) return TokenIssueResult.failure("System OIDC session is unavailable");
            return acl.issueSystemOidcToken(session.userId(), session.provider(), session.subject(),
                    Math.min(3600, session.expiresAt() - now));
        }
        return acl.issueOrganizationToken(session.organization(), session.userId(),
                session.provider().issuer().toString(), session.subject(), Math.min(3600, session.expiresAt() - now));
    }

    synchronized String recordActivity(HttpServletRequest request, SecurityContext context) {
        String path = OrionHttpExchange.routePath(request);
        if (path == null || !path.startsWith("/api/") || path.startsWith("/api/auth/")
                || path.equals(OrionAdminPaths.LIFECYCLE_STATE)
                || path.equals("/api/health") || path.equals("/api/ready") || path.equals("/api/live")
                || "OPTIONS".equals(request.getMethod()) || "HEAD".equals(request.getMethod())) return null;
        cleanup();
        String value = cookieValue(request, SESSION_COOKIE);
        String key = sessionKey(value);
        Session session = sessions.get(key);
        if (session == null || context.getUserIdentity().isAnonymous()
                || !session.userId().equals(context.getUserIdentity().getUserId())
                || !context.getUserIdentity().getOrganizationId().equals(Optional.ofNullable(session.organization()))) {
            return null;
        }
        try {
            if (!current(session)) {
                removeSession(key);
                return null;
            }
        } catch (IllegalArgumentException unavailable) {
            removeSession(key);
            return null;
        }
        long now = clock.instant().getEpochSecond();
        Session active = new Session(session.organization(), session.provider(), session.userId(), session.subject(),
                session.origin(), session.authenticatedAt(), now, session.systemGeneration());
        if (now != session.lastActiveAt()) saveSession(key, active);
        return sessionCookie(value, active.expiresAt() - now);
    }

    private synchronized OrionHttpResponse logout(HttpServletRequest request) {
        cleanup();
        removeSession(sessionKey(cookieValue(request, SESSION_COOKIE)));
        return OrionHttpResponse.empty(204).withHeader("Set-Cookie", sessionCookie("", 0));
    }

    private static OrionHttpResponse tokenResponse(TokenIssueResult.Success token, Session session) {
        return OrionHttpResponse.ok(Map.of("token", token.token(), "expiresAt", token.expiresAtEpochSecond(),
                "organization", Optional.ofNullable(session.organization()).map(OrganizationId::value).orElse(""),
                "scope", session.organization() == null ? "system" : "organization", "userId", session.userId()));
    }

    private static OrionHttpResponse expiredSession() {
        return OrionHttpResponse.empty(401).withHeader("Set-Cookie", sessionCookie("", 0));
    }

    private static String sessionCookie(String value, long seconds) {
        return SESSION_COOKIE + "=" + value + "; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age=" + seconds;
    }

    private static String sessionKey(String value) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private Verified verified(HttpServletRequest request, JsonNode body) {
        cleanup();
        Verified login = verified.get(body.path("ticket").asText());
        if (login == null || !login.attempt().browser().equals(browser(request))) {
            throw new IllegalArgumentException("Login is unavailable");
        }
        requireCurrent(login.attempt());
        return login;
    }

    private void requireCurrent(Attempt attempt) {
        if (!provider(attempt.organization(), attempt.provider().id()).equals(attempt.provider())
                || attempt.organization() == null
                        && !systemProviderVersion(attempt.provider()).equals(attempt.systemProviderVersion())
                || !publicOrigin().resolve("/api/auth/oidc/callback").equals(attempt.callback())) {
            throw new IllegalArgumentException("OIDC configuration changed");
        }
    }

    private OidcProvider provider(OrganizationId organization, String id) {
        for (OidcProvider provider : configuredProviders(organization)) {
            if (provider.id().equals(id)) {
                return provider;
            }
        }
        throw new IllegalArgumentException("Provider is unavailable");
    }

    private List<OidcProvider> configuredProviders(OrganizationId organization) {
        return organization == null ? editor.current().result()
                .valueOrFailure("Cannot read configuration document")
                .system().oidcProviders()
                : accounts.organization(organization).oidcProviders();
    }

    private static OrganizationId organization(String scope, String organization) {
        if ("system".equals(scope)) {
            if (organization != null) throw new IllegalArgumentException("Conflicting sign-in scope");
            return null;
        }
        if (scope != null && !scope.equals("organization")) {
            throw new IllegalArgumentException("Invalid sign-in scope");
        }
        return new OrganizationId(organization);
    }

    private User linkedUser(OrganizationId organization, String issuer, String subject) {
        return organization == null ? acl.findSystemOidcUser(issuer, subject)
                : accounts.linkedUser(organization, issuer, subject);
    }

    private String systemProviderVersion(OidcProvider provider) {
        for (ConfigurationSecret secret : editor.current().result()
                .valueOrFailure("Cannot read configuration document")
                .system().secrets()) {
            if (secret.id().equals(provider.secret())) return sessionKey(secret.envelope());
        }
        throw new IllegalArgumentException("System OIDC secret is unavailable");
    }

    private boolean current(Session session) {
        return session.origin().equals(publicOrigin())
                && session.provider().equals(provider(session.organization(), session.provider().id()))
                && (session.organization() != null || acl.systemOidcGeneration(session.userId(),
                        session.provider(), session.subject()).filter(value -> value.equals(session.systemGeneration()))
                                .isPresent());
    }

    URI publicOrigin() {
        URI uri = editor.current().result()
                .valueOrFailure("Cannot read configuration document")
                .system().https().orElseThrow().publicUrl();
        if (uri == null || !"https".equals(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) {
            throw new IllegalStateException("Configure the public HTTPS origin first");
        }
        return uri.resolve("/");
    }

    private void requireOrigin(HttpServletRequest request) {
        String contentType = request.getContentType();
        if (contentType == null || !contentType.split(";", 2)[0].equalsIgnoreCase("application/json")) {
            throw new IllegalArgumentException("JSON is required");
        }
        String origin = request.getHeader("Origin");
        if (origin == null || !publicOrigin().equals(URI.create(origin).resolve("/"))) {
            throw new IllegalArgumentException("Same-origin request is required");
        }
    }

    private void cleanup() {
        long now = clock.instant().getEpochSecond();
        loadSessions();
        for (String key : new ArrayList<>(sessions.keySet())) {
            if (sessions.get(key).expiresAt() <= now) removeSession(key);
        }
        attempts.values().removeIf(attempt -> attempt.expiresAt() <= now);
        verified.values().removeIf(login -> login.attempt().expiresAt() <= now);
    }

    private ConfigurationSecretContext sessionContext(String key) {
        return new ConfigurationSecretContext("oidc-session/" + key, "browser-session-v1");
    }

    private void loadSessions() {
        if (sessionsLoaded) return;
        Map<String, Session> loaded = new HashMap<>();
        try {
            Files.createDirectories(sessionDirectory);
            try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(sessionDirectory, "*.session")) {
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    String key = name.substring(0, name.length() - ".session".length());
                    if (!key.matches("[A-Za-z0-9_-]{43}")) continue;
                    byte[] plaintext = null;
                    try {
                        if (Files.isSymbolicLink(file) || Files.size(file) > 65536) {
                            throw new IllegalArgumentException("Invalid session file");
                        }
                        plaintext = keyMaterial.open(keyMaterial.configurationCipherKey(),
                                sessionCodec.parse(Files.readString(file)), sessionContext(key));
                        Session session = mapper.readValue(plaintext, Session.class);
                        long now = clock.instant().getEpochSecond();
                        if (session.authenticatedAt() <= 0 || session.lastActiveAt() < session.authenticatedAt()
                                || session.lastActiveAt() > now || session.expiresAt() <= now
                                || session.userId() == null || session.subject() == null
                                || !current(session)) {
                            throw new IllegalArgumentException("Session is unavailable");
                        }
                        if (loaded.size() >= 4096) throw new IOException("Too many stored browser sessions");
                        loaded.put(key, session);
                    } catch (GeneralSecurityException | IllegalArgumentException invalid) {
                        Files.deleteIfExists(file);
                    } finally {
                        if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
                    }
                }
            }
            sessions.putAll(loaded);
            sessionsLoaded = true;
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot load browser sessions", failure);
        }
    }

    private void saveSession(String key, Session session) {
        byte[] plaintext = null;
        Path temporary = null;
        Throwable primary = null;
        try {
            plaintext = mapper.writeValueAsBytes(session);
            String envelope = sessionCodec.serialize(keyMaterial.seal(
                    keyMaterial.configurationCipherKey(), plaintext, sessionContext(key)));
            if (envelope.length() > 65536) throw new IOException("Browser session is too large");
            temporary = Files.createTempFile(sessionDirectory, ".session-", ".tmp");
            Files.writeString(temporary, envelope);
            try (java.nio.channels.FileChannel file = java.nio.channels.FileChannel.open(
                    temporary, java.nio.file.StandardOpenOption.WRITE)) {
                file.force(true);
            }
            Files.move(temporary, sessionDirectory.resolve(key + ".session"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            sessions.put(key, session);
        } catch (IOException | GeneralSecurityException failure) {
            IllegalStateException persistence = new IllegalStateException("Cannot persist browser session", failure);
            primary = persistence;
            throw persistence;
        } catch (RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            if (plaintext != null) Arrays.fill(plaintext, (byte) 0);
            removeTemporarySessionFile(temporary, primary);
        }
    }

    static void removeTemporarySessionFile(Path temporary, Throwable primary) {
        if (temporary != null) {
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException failure) {
                if (primary != null) {
                    primary.addSuppressed(failure);
                } else {
                    throw new UncheckedIOException("Cannot remove temporary session file", failure);
                }
            }
        }
    }

    private void removeSession(String key) {
        try {
            Files.deleteIfExists(sessionDirectory.resolve(key + ".session"));
            sessions.remove(key);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot delete browser session", failure);
        }
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String browser(HttpServletRequest request) {
        return cookieValue(request, COOKIE);
    }

    private static String cookieValue(HttpServletRequest request, String name) {
        String value = "";
        if (request.getCookies() != null) {
            for (Cookie cookie : request.getCookies()) {
                if (cookie.getName().equals(name)) {
                    if (!value.isEmpty()) {
                        return "";
                    }
                    value = cookie.getValue();
                }
            }
        }
        return value;
    }

    private static String cookie(String value, int seconds) {
        return COOKIE + "=" + value + "; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=" + seconds;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private record Attempt(OrganizationId organization, OidcProvider provider, OidcClient.Metadata metadata,
            String invitation, String browser, String nonce, String verifier, URI callback, long expiresAt,
            String systemProviderVersion) { }
    private record Session(OrganizationId organization, OidcProvider provider, String userId, String subject,
            URI origin, long authenticatedAt, long lastActiveAt, String systemGeneration) {
        long expiresAt() {
            long idleDeadline = lastActiveAt + provider.idleTimeoutSeconds();
            return provider.reauthenticationTimeoutSeconds() == 0 ? idleDeadline
                    : Math.min(idleDeadline, authenticatedAt + provider.reauthenticationTimeoutSeconds());
        }
    }
    private record Verified(Attempt attempt, OidcClient.Identity identity) { }
}
