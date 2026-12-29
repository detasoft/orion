package pro.deta.orion.config;

import pro.deta.orion.internal.ChangeMetadata;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.util.VcRevision;

/**
 * Reads document results with independent storage revisions and saves against an expected revision.
 * Reading throws if the storage revision cannot be determined; Absent means confirmed absence.
 * INVALID_CONTENT means source bytes were read but cannot be decoded as a configuration document.
 * A revision is current while it identifies the same configuration content.
 */
public interface OrionVersionedConfigurationStorage {
    OrionDocumentRevision load();

    OrionDocumentRevision load(VcRevision.Stored revision);

    /** Confirms a validated document for storage that retains the applied revision. */
    default void accept(VcRevision.Stored revision) {}

    default boolean isCurrent(VcRevision revision) {
        return load().revision().equals(revision);
    }

    VcRevision.Stored save(VcRevision expectedRevision, OrionDocument document, ChangeMetadata metadata);
}
