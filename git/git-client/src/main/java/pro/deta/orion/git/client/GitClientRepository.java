package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;

import java.io.IOException;
import java.io.UncheckedIOException;
import pro.deta.orion.transport.client.Credentials;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static pro.deta.orion.git.client.GitClientService.*;
import static pro.deta.orion.git.parser.v2.data.RefUpdateResult.Status.*;

/** A remote peer. Each exchange selects commands from its own advertisement. */
public final class GitClientRepository implements GitRepository {
    private final URI uri;
    private final GitClientTransport transport;
    private final GitClientOptions options;

    /** Opens the repository at {@code remote} with default options; see {@link #open(URI, Credentials, GitClientOptions)}. */
    public static GitClientRepository open(URI remote, Credentials credentials) {
        return open(remote, credentials, GitClientOptions.defaults());
    }

    /**
     * Checks the address and credential kind, then selects the transport for the URI scheme. Nothing is sent until
     * the first exchange, and the credentials stay owned by the caller.
     */
    public static GitClientRepository open(URI remote, Credentials credentials, GitClientOptions options) {
        credentials.validate(remote);
        try {
            GitTransportScheme scheme = GitTransportScheme.from(remote);
            GitClientTransport transport = switch (scheme) {
                case SSH -> {
                    GitCommandClientTransport.repository(remote);
                    yield new GitCommandClientTransport(credentials);
                }
                case HTTP, HTTPS -> {
                    boolean allowHttp = scheme == GitTransportScheme.HTTP;
                    GitSmartHttpClientTransport.validate(remote, allowHttp);
                    yield new GitSmartHttpClientTransport(credentials, allowHttp);
                }
                case FILE, GIT -> (service, uri, settings) -> {
                    credentials.validate(uri);
                    GitClientTransport client = scheme == GitTransportScheme.FILE
                            ? new GitCommandClientTransport(credentials) : new GitTcpClientTransport();
                    return client.open(service, uri, settings);
                };
            };
            return new GitClientRepository(remote, transport, options);
        } catch (GitClientTransportException invalid) {
            throw new IllegalArgumentException(invalid.getMessage(), invalid);
        }
    }

    GitClientRepository(URI uri, GitClientTransport transport, GitClientOptions options) {
        this.uri = Objects.requireNonNull(uri);
        this.transport = Objects.requireNonNull(transport);
        this.options = Objects.requireNonNull(options);
    }

    public GitClientResult<GitRemoteAdvertisement> discover(GitClientService service) {
        return exchange(service, (wire, advertised) -> advertised);
    }

    @Override
    public Map<String, String> refs() throws GitClientException {
        return refs(require(discover(UPLOAD_PACK)));
    }

    @Override
    public void fetch(Fetch selection) throws IOException {
        transfer(UPLOAD_PACK, (wire, advertised) -> {
            List<ObjectId> wants;
            try {
                wants = selection.wants(refs(advertised));
            } catch (IOException local) {
                throw new UncheckedIOException(local);
            }
            if (!wants.isEmpty()) {
                wire.fetch(advertised, new GitUploadPackRequest<>(hex(wants), hex(selection.haves()), input -> {
                    selection.ingest(input);
                    return true;
                }, ignored -> { }));
            }
            return true;
        });
    }

    @Override
    public PushResult push(UpdateSelection selection, boolean atomic, PackSource source) throws IOException {
        return transfer(RECEIVE_PACK, (wire, advertised) -> {
            Map<String, String> refs = refs(advertised);
            List<RefUpdate> updates;
            try {
                updates = List.copyOf(selection.select(refs));
            } catch (IOException local) {
                throw new UncheckedIOException(local);
            }
            if (updates.isEmpty()) return new PushResult(refs, "ok", List.of());
            Optional<PushResult> preflight = PushResult.preflight(refs, updates);
            if (preflight.isPresent()) return preflight.get();
            List<GitReceivePackRequest.Command> commands = new ArrayList<>(updates.size());
            for (RefUpdate update : updates) {
                commands.add(new GitReceivePackRequest.Command(
                        update.expectedOld().map(ObjectId::toHex).orElse(GitClientValidation.NULL_ID),
                        update.newId().map(ObjectId::toHex).orElse(GitClientValidation.NULL_ID),
                        update.ref().value()));
            }
            GitReceivePackResult response = wire.push(advertised, new GitReceivePackRequest(
                    commands, source::write, atomic && commands.size() > 1));
            List<RefUpdateResult> results = new ArrayList<>(updates.size());
            for (int i = 0; i < updates.size(); i++) {
                GitReceivePackResult.RefStatus status = response.refs().get(i);
                RefUpdateResult.Status outcome = !"ok".equals(response.unpackStatus()) ? STORAGE_ERROR
                        : status.accepted() ? APPLIED : REJECTED;
                results.add(new RefUpdateResult(updates.get(i), outcome, Optional.empty()));
            }
            return new PushResult(refs, response.unpackStatus(), results);
        });
    }

    private <T> T transfer(GitClientService service, Exchange<T> action) throws IOException {
        try {
            return require(exchange(service, action));
        } catch (UncheckedIOException local) {
            throw local.getCause();
        }
    }

    private static List<String> hex(List<ObjectId> ids) {
        return ids.stream().map(ObjectId::toHex).toList();
    }

    private static Map<String, String> refs(GitRemoteAdvertisement advertisement) {
        Map<String, String> refs = new LinkedHashMap<>();
        for (GitRemoteAdvertisement.Ref ref : advertisement.refs()) refs.put(ref.name(), ref.objectId());
        return Map.copyOf(refs);
    }

    private static <T> T require(GitClientResult<T> result) throws GitClientException {
        if (result instanceof GitClientResult.Success<T> success) return success.value();
        throw new GitClientException(((GitClientResult.Failed<T>) result).failure());
    }

    <T> GitClientResult<T> exchange(GitClientService service, Exchange<T> action) {
        return GitBlockingClientExecutor.execute(transport, service, uri, options, session -> {
            GitBlockingClientWire wire = new GitBlockingClientWire(session, options.maximumPackBytes());
            try {
                return action.run(wire, wire.readAdvertisement(service));
            } catch (GitClientException error) {
                throw error;
            } catch (IOException error) {
                GitClientFailure.Kind kind = GitClientFailure.Kind.TRANSPORT_UNAVAILABLE;
                boolean retryable = true;
                if (error instanceof GitClientTransportException failure) {
                    kind = failure.kind();
                    retryable = failure.retryable();
                }
                throw new GitClientException(new GitClientFailure(kind, wire.phase(), retryable,
                        "Git " + service.command() + " exchange failed", error));
            }
        });
    }

    @FunctionalInterface
    interface Exchange<T> {
        T run(GitBlockingClientWire wire, GitRemoteAdvertisement advertised) throws IOException;
    }
}
