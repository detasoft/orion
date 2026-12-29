package pro.deta.orion.acme;

import java.util.Objects;
import java.util.Optional;

import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.event.type.OrionEvent;
import pro.deta.orion.keymaterial.KeyMaterialId;

/** Reports exact versions activated by ACME when the configuration snapshot they belong to did not change. */
public final class HttpsCertificateActivated extends OrionEvent {
    private final OrionDocumentRevision snapshot;
    private final KeyMaterialId identity;
    private final Optional<KeyMaterialId> issuer;

    public HttpsCertificateActivated(OrionDocumentRevision snapshot, KeyMaterialId identity,
            Optional<KeyMaterialId> issuer) {
        this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
        this.identity = Objects.requireNonNull(identity, "identity");
        this.issuer = Objects.requireNonNull(issuer, "issuer");
    }

    public OrionDocumentRevision snapshot() {
        return snapshot;
    }

    public KeyMaterialId identity() {
        return identity;
    }

    public Optional<KeyMaterialId> issuer() {
        return issuer;
    }
}
