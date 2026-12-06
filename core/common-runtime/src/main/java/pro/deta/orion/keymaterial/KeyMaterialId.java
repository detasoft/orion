package pro.deta.orion.keymaterial;

/** Identifies material by alias and version; zero selects the latest version on configuration load. */
public record KeyMaterialId(String alias, long version) {
    public KeyMaterialId {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("Material alias must not be blank");
        }
        alias = alias.trim();
        if (version < 0) {
            throw new IllegalArgumentException("Material version must not be negative");
        }
    }
}
