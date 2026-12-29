package pro.deta.orion.keymaterial;

import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Builds generation parameters or a certificate chain for an existing key.
 * Only EC and Ed25519 allow a size of zero to delegate the choice to the provider.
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

    public record Chain(List<X509Certificate> certificates, Optional<KeyMaterialId> issuer) {
        public Chain {
            certificates = List.copyOf(certificates);
            if (certificates.isEmpty()) {
                throw new IllegalArgumentException("Certificate chain must not be empty");
            }
            Objects.requireNonNull(issuer, "issuer");
        }
    }

    public static final class Builder {
        private final Set<KeyMaterialPurpose> purposes = EnumSet.noneOf(KeyMaterialPurpose.class);
        private KeyMaterialAlgorithm algorithm;
        private Integer size;
        private List<? extends Certificate> chain;
        private Optional<KeyMaterialId> issuer = Optional.empty();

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

        public Builder chain(List<? extends Certificate> value) {
            chain = Objects.requireNonNull(value);
            return this;
        }

        public Builder issuer(Optional<KeyMaterialId> value) {
            issuer = Objects.requireNonNull(value);
            return this;
        }

        public Chain buildChain() throws GeneralSecurityException {
            if (!purposes.isEmpty() || algorithm != null || size != null) {
                throw new IllegalArgumentException("Cannot mix a chain and generation parameters");
            }
            return new Chain(CertificateIdentity.requireX509Chain(chain), issuer);
        }

        public KeySpec build() {
            if (chain != null || issuer.isPresent()) {
                throw new IllegalArgumentException("Use buildChain for a certificate chain");
            }
            if (size == null) throw new IllegalArgumentException("Key size is required");
            return new KeySpec(purposes, algorithm, size);
        }
    }
}
