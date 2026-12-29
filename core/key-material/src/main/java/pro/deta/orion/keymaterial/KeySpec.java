package pro.deta.orion.keymaterial;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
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

        static List<X509Certificate> requireX509Chain(
                List<? extends Certificate> certificateChain) throws GeneralSecurityException {
            if (certificateChain == null || certificateChain.isEmpty()) {
                throw new IllegalArgumentException("Certificate chain must not be empty");
            }
            List<X509Certificate> certificates = new ArrayList<>();
            for (Certificate certificate : certificateChain) {
                if (!(certificate instanceof X509Certificate x509Certificate)) {
                    throw new GeneralSecurityException("Certificate chain contains a non-X.509 certificate");
                }
                certificates.add(x509Certificate);
            }
            return List.copyOf(certificates);
        }

        static void validateCertificateChain(
                List<X509Certificate> chain,
                PublicKey identityPublicKey,
                Optional<X509Certificate> root) throws GeneralSecurityException {
            if (!publicKeysMatch(identityPublicKey, chain.getFirst().getPublicKey())) {
                throw new GeneralSecurityException("Certificate leaf public key does not match TLS identity");
            }
            requireValidChain(chain);
            if (root.isPresent()) {
                X509Certificate issuerRoot = root.orElseThrow();
                issuerRoot.checkValidity();
                if (issuerRoot.getBasicConstraints() < 0) {
                    throw new GeneralSecurityException("Configured issuer root is not a certificate authority");
                }
                verifyCertificate(chain.getLast(), issuerRoot, "issuer root");
                verifyCertificate(issuerRoot, issuerRoot, "issuer root self-signature");
            }
        }

        /** Checks what the chain proves on its own: validity now, CA issuers and their signatures, no root. */
        private static void requireValidChain(List<X509Certificate> chain) throws GeneralSecurityException {
            for (X509Certificate certificate : chain) {
                certificate.checkValidity();
            }
            if (chain.size() > 1 && isSelfSigned(chain.getLast())) {
                throw new GeneralSecurityException(
                        "TLS identity certificate chain must not include the issuer root");
            }
            for (int index = 1; index < chain.size(); index++) {
                if (chain.get(index).getBasicConstraints() < 0) {
                    throw new GeneralSecurityException(
                            "TLS identity certificate chain contains a non-CA issuer");
                }
            }
            for (int index = 0; index + 1 < chain.size(); index++) {
                verifyCertificate(chain.get(index), chain.get(index + 1), "certificate chain signature");
            }
        }

        private static void verifyCertificate(
                X509Certificate certificate,
                X509Certificate issuer,
                String label) throws GeneralSecurityException {
            try {
                certificate.verify(issuer.getPublicKey());
            } catch (GeneralSecurityException | RuntimeException failure) {
                throw new GeneralSecurityException("Invalid " + label, failure);
            }
        }

        static boolean isSelfSigned(X509Certificate certificate) {
            if (!certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
                return false;
            }
            try {
                certificate.verify(certificate.getPublicKey());
                return true;
            } catch (GeneralSecurityException | RuntimeException failure) {
                return false;
            }
        }

        private static boolean publicKeysMatch(
                PublicKey expected,
                PublicKey actual) {
            if (expected == null || actual == null) {
                return false;
            }
            return expected.getAlgorithm().equalsIgnoreCase(actual.getAlgorithm())
                    && Arrays.equals(expected.getEncoded(), actual.getEncoded());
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
            List<X509Certificate> certificates = Chain.requireX509Chain(chain);
            Chain.requireValidChain(certificates);
            return new Chain(certificates, issuer);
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
