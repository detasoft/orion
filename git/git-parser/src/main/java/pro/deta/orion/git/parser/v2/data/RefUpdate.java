package pro.deta.orion.git.parser.v2.data;

import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.trace.Traceable;

import java.util.Objects;
import java.util.Optional;

/**
 * Describes a conditional ref update submitted through GitIndexAccess.
 * An empty expectedOld requires the ref to be absent (creation); an empty newId requests deletion.
 * With both IDs present, replace the value only if it matches expectedOld, including for force updates.
 * The ref and both Optional containers must be non-null; both IDs cannot be absent at once.
 * Opening an access with updates checks expected values immediately. Apply rechecks them under the
 * index lock before publication. A failed ref update does not undo independent pack publication.
 */
public record RefUpdate(RefId ref, Optional<ObjectId> expectedOld, Optional<ObjectId> newId) implements Traceable {
    @Override
    public String traceValue() {
        return ref.value();
    }

    public RefUpdate {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(expectedOld, "expectedOld");
        Objects.requireNonNull(newId, "newId");
        if (expectedOld.isEmpty() && newId.isEmpty()) {
            throw new IllegalArgumentException("Ref update must contain an expected or new object ID");
        }
    }

    public static RefUpdate fromWire(String ref, String expectedOld, String newId) {
        ObjectId oldObject = new ObjectId(expectedOld);
        ObjectId newObject = new ObjectId(newId);
        if (oldObject.byteLength() != newObject.byteLength()) {
            throw new IllegalArgumentException("Ref update cannot mix object hash algorithms");
        }
        String zero = "0".repeat(expectedOld.length());
        return new RefUpdate(new RefId(ref), expectedOld.equals(zero) ? Optional.empty() : Optional.of(oldObject),
                newId.equals(zero) ? Optional.empty() : Optional.of(newObject));
    }

}
