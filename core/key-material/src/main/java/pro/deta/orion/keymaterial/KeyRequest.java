package pro.deta.orion.keymaterial;

import java.util.Objects;

/** A key that must exist under the exact id, generated from the spec when its alias is new. */
public record KeyRequest(KeyMaterialId id, KeySpec spec) {
    public KeyRequest {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(spec, "spec");
    }
}
