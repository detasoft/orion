package pro.deta.orion.transport.http;

import pro.deta.orion.internal.ChangeMetadata;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.LoggerFactory;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.config.OrionConfigurationModification;
import pro.deta.orion.config.OrionConfigurationConcurrentUpdateException;
import pro.deta.orion.auth.SecurityContext;
import pro.deta.orion.command.audit.CommandAuditRecord;
import pro.deta.orion.command.audit.CommandAuditSink;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory.SyncObservation;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.Connection;
import pro.deta.orion.schema.orion.v2.ConnectionReference;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.OrionUtils;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Administers system proxy bindings through revision-checked configuration updates and safe audit records. */
public final class OrionAdminProxiesRoute extends BaseAdminRoute {
    private final NativeGitRepositoryFactory provider;
    private final OrionConfigurationEditor editor;
    private final ConfigurationSecrets secrets;
    private final CommandAuditSink audit;
    private final ObjectMapper mapper;

    @Inject
    public OrionAdminProxiesRoute(NativeGitRepositoryFactory provider,
            OrionConfigurationEditor editor, ConfigurationSecrets secrets,
            CommandAuditSink audit, ObjectMapper mapper) {
        super(OrionAdminPaths.PROXIES, OrionHttpRouteDefinition.Method.GET, OrionHttpRouteDefinition.Method.POST);
        this.provider = provider;
        this.editor = editor;
        this.secrets = secrets;
        this.audit = audit;
        this.mapper = mapper;
    }

    @Override
    protected OrionHttpResponse doGet(HttpServletRequest req) {
        OrionDocumentRevision snapshot = editor.current();
        List<AliasResponse> aliases = new ArrayList<>();
        OrionDocument.SystemConfiguration system = snapshot.result()
                .valueOrFailure("Cannot read configuration document").system();
        for (GitProxyBinding binding : system.proxies()) {
            aliases.add(project(binding, system, provider.syncObservation(binding)));
        }
        return OrionHttpResponse.ok(new AliasListResponse(aliases, ((VcRevision.Stored) snapshot.revision()).value()));
    }

    @Override
    protected OrionHttpResponse doPost(HttpServletRequest req) {
        long started = System.nanoTime();
        MutationRequest request = null;
        String action = "invalid";
        String alias = "";
        String resultCode = "configuration-unavailable";
        OrionHttpResponse response = OrionHttpResponse.json(503, Map.of("status", resultCode));
        try {
            request = mapper.readValue(req.getInputStream(), MutationRequest.class);
            if (request == null || request.action() == null || !"system".equals(request.scope())
                    || request.alias() == null || request.revision() == null || request.revision().isBlank()
                    || !Set.of("create", "update", "replace-credential", "retry").contains(request.action())) {
                throw new IllegalArgumentException("Invalid proxy mutation");
            }
            action = request.action();
            RemoteAlias selected = new RemoteAlias(request.alias());
            alias = selected.value();
            VcRevision expected = new VcRevision.Stored(request.revision());
            VcRevision saved = expected;
            if (action.equals("retry")) {
                if (request.bootstrap() != null || request.hasTransportSettings()) {
                    throw new IllegalArgumentException("Retry accepts no configuration changes");
                }
            } else {
                MutationRequest mutation = request;
                SecurityContext context = (SecurityContext) req.getAttribute(
                        OrionAuthorizationFilter.SECURITY_CONTEXT_ATTRIBUTE);
                OrionConfigurationModification edit = editor.edit(expected,
                        new ChangeMetadata(new UserEmail(context.getUserIdentity().getUserId(), ""),
                                "proxy " + action + " " + alias));
                try {
                    edit.update(document -> update(document, selected, mutation));
                    edit.apply();
                    saved = edit.revision();
                } finally {
                    edit.discard();
                }
            }
            OrionDocument document = awaitApplied(expected, saved);
            GitProxyBinding binding = find(document, selected);
            SyncObservation observation = action.equals("retry")
                    ? retry(binding) : provider.syncObservation(binding);
            if (!editor.current().revision().equals(saved)) {
                throw new OrionConfigurationConcurrentUpdateException("Revision changed during sync", null);
            }
            String status = action.equals("retry") ? "retried" : "saved";
            resultCode = status + ":" + wireStatus(observation);
            response = OrionHttpResponse.json(action.equals("create") ? 201 : 200,
                    new MutationResponse(status, project(binding, document.system(), observation),
                            ((VcRevision.Stored) saved).value()));
        } catch (OrionConfigurationConcurrentUpdateException failure) {
            resultCode = "configuration-conflict";
            response = OrionHttpResponse.json(409, Map.of("status", resultCode));
        } catch (Rejected failure) {
            resultCode = failure.getMessage();
            response = OrionHttpResponse.json(400, Map.of("status", resultCode));
        } catch (IOException | IllegalArgumentException failure) {
            resultCode = "invalid-request";
            response = OrionHttpResponse.json(400, Map.of("status", resultCode));
        } catch (RuntimeException failure) {
            resultCode = "configuration-unavailable";
            response = OrionHttpResponse.json(503, Map.of("status", resultCode));
        } finally {
            if (request != null && request.credential() != null) {
                Arrays.fill(request.credential(), '\0');
            }
            recordAudit(req, action, alias, response.status(), resultCode, System.nanoTime() - started);
        }
        return response;
    }

    private OrionDocument awaitApplied(VcRevision previous, VcRevision saved) {
        if (!OrionUtils.waitForCondition(() -> {
            VcRevision current = editor.current().revision();
            if (current.equals(saved)) return provider.applied(saved);
            if (current.equals(previous)) return false;
            throw new OrionConfigurationConcurrentUpdateException("Saved revision superseded", null);
        })) {
            throw new IllegalStateException("Saved proxy configuration was not activated");
        }
        OrionDocumentRevision active = editor.current();
        if (!active.revision().equals(saved)) {
            throw new OrionConfigurationConcurrentUpdateException("Configuration changed before sync", null);
        }
        return active.result().valueOrFailure("Cannot read configuration document");
    }

    private SyncObservation retry(GitProxyBinding binding) {
        Result<SyncObservation> result = provider.retry(binding.alias());
        if (result instanceof Result.Success<SyncObservation> success) return success.value();
        return provider.syncObservation(binding);
    }

    private OrionDocument update(OrionDocument document, RemoteAlias alias, MutationRequest request) {
        GitProxyBinding existing = null;
        for (GitProxyBinding binding : document.system().proxies()) {
            if (binding.alias().equals(alias)) existing = binding;
        }
        boolean create = request.action().equals("create");
        boolean replace = request.action().equals("replace-credential");
        if (create == (existing != null)) throw new Rejected(create ? "alias-exists" : "alias-not-found");
        if (existing != null && existing.source() instanceof GitProxyBinding.Bootstrap) {
            throw new Rejected("bootstrap-source-fixed");
        }
        if (request.bootstrap() != null) {
            if (!create || !"configuration".equals(request.bootstrap()) || request.hasTransportSettings()
                    || !provider.hasConfigurationProxy()) {
                throw new Rejected("invalid-bootstrap-source");
            }
            List<GitProxyBinding> bindings = new ArrayList<>(document.system().proxies());
            bindings.add(new GitProxyBinding(alias, new GitProxyBinding.Bootstrap(), null));
            return withProxies(document, bindings, document.system().connections());
        }
        if (create && (request.upstream() == null || request.ref() == null)) {
            throw new Rejected("upstream-and-ref-required");
        }
        if ((!create && !replace && request.credential() != null) || (replace && request.credential() == null)) {
            throw new Rejected("explicit-credential-replacement-required");
        }
        URI upstream = request.upstream() == null ? existing.upstream(document.system()) : URI.create(request.upstream());
        String ref = request.ref() == null ? existing.ref() : request.ref();
        GitCredentialKind kind = request.credentialKind() == null
                ? (existing == null ? GitCredentialKind.NONE : existing.credentialKind(document.system()))
                : GitCredentialKind.valueOf(request.credentialKind());
        Optional<String> secret = existing == null ? Optional.empty() : existing.secret(document.system());
        boolean newSecret = secret.isEmpty();
        if (replace && secret.isPresent()) {
            for (GitProxyBinding binding : document.system().proxies()) {
                if (!binding.alias().equals(alias) && binding.secret(document.system()).equals(secret)) newSecret = true;
            }
            for (Connection connection : document.system().connections()) {
                boolean own = existing != null && existing.source() instanceof GitProxyBinding.Ssh ssh
                        && ssh.connection().name().equals(connection.name());
                if (!own && connection.referencesSecret(secret.orElseThrow())) newSecret = true;
            }
            if (document.system().https().flatMap(value -> value.acme()).flatMap(value -> value.eabSecret())
                    .equals(secret)) newSecret = true;
        }
        if (kind == GitCredentialKind.NONE) {
            if (request.credential() != null) throw new Rejected("credential-not-supported");
            secret = Optional.empty();
        } else if (newSecret) {
            if (request.credential() == null) throw new Rejected("credential-required");
            secret = Optional.of("proxy-" + UUID.randomUUID());
        }
        Optional<String> username = request.username() == null
                ? (existing == null ? Optional.empty() : existing.username(document.system())) : Optional.of(request.username());
        if (kind != GitCredentialKind.PASSWORD || "ssh".equalsIgnoreCase(upstream.getScheme())) {
            username = Optional.empty();
        }
        URI previousUpstream = existing == null ? null : existing.upstream(document.system());
        URI selectedUpstream = GitProxyBinding.canonicalUpstream(upstream);
        boolean sameSshServer = previousUpstream != null && "ssh".equals(previousUpstream.getScheme())
                && "ssh".equals(selectedUpstream.getScheme())
                && previousUpstream.getHost().equals(selectedUpstream.getHost())
                && previousUpstream.getPort() == selectedUpstream.getPort();
        Set<String> knownHosts = request.knownHosts() == null
                ? (sameSshServer ? existing.knownHosts(document.system()) : Set.of())
                : request.knownHosts();
        if (!"ssh".equalsIgnoreCase(upstream.getScheme())) knownHosts = Set.of();
        List<Connection> connections = new ArrayList<>(document.system().connections());
        GitProxyBinding.Source transport;
        if ("ssh".equalsIgnoreCase(upstream.getScheme())) {
            String connectionName = existing != null && existing.source() instanceof GitProxyBinding.Ssh ssh
                    ? ssh.connection().name() : alias.value() + "-ssh";
            Connection.Ssh replacementConnection = Connection.Ssh.fromUpstream(connectionName, upstream, kind,
                    secret, knownHosts);
            if (existing != null && existing.source() instanceof GitProxyBinding.Ssh) {
                Connection.Ssh previousConnection = existing.sshConnection(document.system());
                if (!previousConnection.equals(replacementConnection) || replace) {
                    for (GitProxyBinding other : document.system().proxies()) {
                        if (!other.alias().equals(alias) && other.source() instanceof GitProxyBinding.Ssh otherSsh
                                && otherSsh.connection().name().equals(connectionName)) {
                            throw new Rejected("shared-connection-requires-explicit-edit");
                        }
                    }
                }
                connections.set(connections.indexOf(previousConnection), replacementConnection);
            } else {
                connections.add(replacementConnection);
            }
            transport = new GitProxyBinding.Ssh(
                    new ConnectionReference(ConnectionReference.Scope.SYSTEM, connectionName), upstream.getRawPath());
        } else {
            transport = new GitProxyBinding.Direct(upstream, kind, secret, username);
        }
        GitProxyBinding replacement = new GitProxyBinding(alias, transport, ref);
        var bindings = new ArrayList<GitProxyBinding>();
        for (GitProxyBinding binding : document.system().proxies()) {
            if (!binding.alias().equals(alias)) {
                if (!(binding.source() instanceof GitProxyBinding.Bootstrap)
                        && binding.upstream(document.system()).equals(selectedUpstream)
                        && binding.ref().equals(replacement.ref())) {
                    throw new Rejected("upstream-already-bound");
                }
                bindings.add(binding);
            }
        }
        bindings.add(replacement);
        if (request.credential() != null) {
            if (request.credential().length == 0) throw new Rejected("credential-required");
            String id = secret.orElseThrow();
            document = newSecret ? secrets.createSystem(document, id, request.credential())
                    : secrets.replaceSystem(document, id, request.credential());
        }
        return withProxies(document, bindings, connections);
    }

    private OrionDocument withProxies(OrionDocument document, List<GitProxyBinding> bindings,
            List<Connection> connections) {
        OrionDocument.SystemConfiguration system = document.system();
        OrionDocument candidate = new OrionDocument(new OrionDocument.SystemConfiguration(
                system.accessControl(), system.https(), system.secrets(), bindings, connections,
                system.oidcProviders(), system.invitations()), document.organizations());
        secrets.validate(candidate);
        return candidate;
    }

    private static GitProxyBinding find(OrionDocument document, RemoteAlias alias) {
        for (GitProxyBinding binding : document.system().proxies()) {
            if (binding.alias().equals(alias)) return binding;
        }
        throw new Rejected("alias-not-found");
    }

    private void recordAudit(HttpServletRequest req, String action, String alias, int status,
            String resultCode, long elapsed) {
        try {
            var context = (SecurityContext) req.getAttribute(OrionAuthorizationFilter.SECURITY_CONTEXT_ATTRIBUTE);
            audit.record(new CommandAuditRecord(context.getUserIdentity().getUserId(), UUID.randomUUID().toString(),
                    "", req.getRemoteAddr(), OrionAdminPaths.PROXIES, action, Map.of("alias", alias),
                    status < 400 ? "success" : "failed", resultCode, elapsed,
                    Map.of("transport", "http", "scope", "system")));
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(OrionAdminProxiesRoute.class).warn("Could not record proxy administration audit");
        }
    }

    private static AliasResponse project(GitProxyBinding binding, OrionDocument.SystemConfiguration system,
            SyncObservation observation) {
        boolean bootstrap = binding.source() instanceof GitProxyBinding.Bootstrap;
        URI upstream = bootstrap ? null : binding.upstream(system);
        return new AliasResponse("system", binding.alias().value(),
                bootstrap ? "configuration" : sanitizedUpstream(upstream),
                bootstrap ? "bootstrap" : upstream.getScheme(), binding.ref(),
                "/r/" + binding.publicRepositoryName() + ".git",
                wireStatus(observation),
                observation.observedAt() == null ? null : observation.observedAt().toString());
    }

    private static String wireStatus(SyncObservation observation) {
        return observation.status().name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    private static String sanitizedUpstream(URI upstream) {
        if (upstream.getRawUserInfo() == null) return upstream.toASCIIString();
        String authority = upstream.getRawAuthority();
        return upstream.getScheme() + "://" + authority.substring(authority.lastIndexOf('@') + 1)
                + upstream.getRawPath();
    }

    private static final class Rejected extends RuntimeException {
        private Rejected(String code) { super(code); }
    }

    public record MutationRequest(String action, String scope, String revision, String alias, String bootstrap,
            String upstream, String ref, String credentialKind, String username, Set<String> knownHosts,
            @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) char[] credential) {
        private boolean hasTransportSettings() {
            return upstream != null || ref != null || credentialKind != null || username != null
                    || knownHosts != null || credential != null;
        }

        @Override public String toString() { return "ProxyMutation[redacted]"; }
    }

    public record MutationResponse(String status, AliasResponse alias, String revision) { }
    public record AliasListResponse(List<AliasResponse> aliases, String revision) { }
    public record AliasResponse(String scope, String alias, String upstream, String transport, String ref,
            String endpoint, String status, String observedAt) { }
}
