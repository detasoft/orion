package pro.deta.orion.util;

import pro.deta.orion.event.type.OrionEvent;

import java.util.Objects;
import java.util.UUID;

public final class VcResourceModified extends OrionEvent {
    private final UUID resourceId;
    private final VcRevision oldRevision;
    private final VcRevision revision;

    public VcResourceModified(UUID resourceId, VcRevision oldRevision, VcRevision revision) {
        this.resourceId = Objects.requireNonNull(resourceId, "resourceId");
        this.oldRevision = Objects.requireNonNull(oldRevision, "oldRevision");
        this.revision = Objects.requireNonNull(revision, "revision");
    }

    public UUID resourceId() {
        return resourceId;
    }

    public VcRevision oldRevision() {
        return oldRevision;
    }

    public VcRevision revision() {
        return revision;
    }
}
