package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import java.util.HashSet;
import java.util.Set;

import static pro.deta.orion.git.parser.wire.exchange.InitialRequestService.RECEIVE_PACK;
import static pro.deta.orion.git.parser.wire.exchange.InitialRequestService.UPLOAD_PACK;

/** Protocol tests need direct exchanges, including requests that repository preflight would reject. */
public final class GitClientExchanges {
    private GitClientExchanges() {
    }

    public static <T> GitClientResult<GitUploadPackResult<T>> fetch(
            GitClientRepository peer, GitUploadPackRequest<T> request) {
        return peer.exchange(UPLOAD_PACK, (wire, advertised) -> wire.fetch(advertised, request));
    }

    public static <T> GitClientResult<GitUploadPackResult<T>> fetchRaw(
            GitClientRepository peer, GitUploadPackRequest<T> request) {
        return peer.exchange(UPLOAD_PACK, (wire, advertised) -> {
            Set<String> capabilities = new HashSet<>(advertised.capabilities());
            capabilities.remove("side-band");
            capabilities.remove("side-band-64k");
            return wire.fetch(new GitRemoteAdvertisement(capabilities, advertised.refs()), request);
        });
    }

    public static GitClientResult<GitReceivePackResult> push(
            GitClientRepository peer, GitReceivePackRequest request) {
        return peer.exchange(RECEIVE_PACK, (wire, advertised) -> wire.push(advertised, request));
    }
}
