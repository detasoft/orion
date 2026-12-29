package pro.deta.orion.keymaterial;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * What to generate: purposes, algorithm and requested size. A size of zero lets the provider choose,
 * which is valid for EC and Ed25519 keys only.
 */
public record KeySpec(Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, int size) {
    public KeySpec {
        purposes = Set.copyOf(Objects.requireNonNull(purposes, "purposes"));
        KeyMaterialEntry.validateMetadata(purposes, algorithm);
        if (size < 0) throw new IllegalArgumentException("Key size must not be negative");
        if (size == 0 && (algorithm == KeyMaterialAlgorithm.RSA || algorithm == KeyMaterialAlgorithm.AES)) {
            throw new IllegalArgumentException(algorithm + " key size must be positive");
        }
        if (purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            throw new IllegalArgumentException("Trust anchors cannot be generated");
        }
    }

    public static KeySpec of(Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, int size) {
        return new KeySpec(purposes, algorithm, size);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** Starts from a stored version: its purposes and algorithm, and its size when it was generated here. */
    public static Builder builder(KeyMaterialEntry entry) {
        Builder builder = new Builder().purposes(entry.purposes()).algorithm(entry.algorithm());
        entry.descriptor().size().ifPresent(builder::size);
        return builder;
    }

    public Builder toBuilder() {
        return new Builder().purposes(purposes).algorithm(algorithm).size(size);
    }

    /** Collects parameters only; build requires purposes, algorithm and size, with no defaults. */
    public static final class Builder {
        private final Set<KeyMaterialPurpose> purposes = EnumSet.noneOf(KeyMaterialPurpose.class);
        private KeyMaterialAlgorithm algorithm;
        private Integer size;

        private Builder() {
        }

        public Builder purposes(Set<KeyMaterialPurpose> values) {
            purposes.clear();
            purposes.addAll(values);
            return this;
        }

        public Builder purpose(KeyMaterialPurpose value) {
            purposes.add(Objects.requireNonNull(value, "purpose"));
            return this;
        }

        public Builder algorithm(KeyMaterialAlgorithm value) {
            algorithm = value;
            return this;
        }

        public Builder size(int value) {
            size = value;
            return this;
        }

        public KeySpec build() {
            if (size == null) throw new IllegalArgumentException("Key size is required");
            return new KeySpec(purposes, algorithm, size);
        }
    }
}
