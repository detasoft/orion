package pro.deta.orion.keymaterial;

import java.security.KeyStore;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;

/** One exact stored material version and its validated metadata and Java content. */
public final class KeyMaterialEntry {
    private final KeyMaterialId id;
    private final Set<KeyMaterialPurpose> purposes;
    private final KeyMaterialAlgorithm algorithm;
    private final KeyStore.Entry content;

    KeyMaterialEntry(KeyMaterialId id, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, KeyStore.Entry content) {
        this.id = Objects.requireNonNull(id, "id");
        validateMetadata(purposes, algorithm);
        this.purposes = Set.copyOf(purposes);
        this.algorithm = algorithm;
        this.content = Objects.requireNonNull(content, "content");
    }

    public KeyMaterialId id() {
        return id;
    }

    public Set<KeyMaterialPurpose> purposes() {
        return purposes;
    }

    public KeyMaterialAlgorithm algorithm() {
        return algorithm;
    }

    KeyStore.Entry content() {
        return content;
    }

    public boolean hasPublicKey() {
        return content instanceof KeyStore.PrivateKeyEntry || content instanceof KeyStore.TrustedCertificateEntry;
    }

    public List<X509Certificate> certificates() throws GeneralSecurityException {
        if (content instanceof KeyStore.SecretKeyEntry) return List.of();
        if (content instanceof KeyStore.TrustedCertificateEntry) return List.of(trustedCertificate());
        List<X509Certificate> chain = storedChain();
        return isStorageChain(chain) ? List.of() : chain;
    }

    static void validateMetadata(Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm) {
        if (purposes == null || purposes.isEmpty()) {
            throw new IllegalArgumentException("Key material purposes must not be empty");
        }
        if (algorithm == null) throw new IllegalArgumentException("Key material algorithm must not be null");
        if (purposes.contains(KeyMaterialPurpose.ACME_ACCOUNT) && purposes.size() != 1) {
            throw new IllegalArgumentException("ACME account keys must have only ACME_ACCOUNT purpose");
        }
        if (purposes.contains(KeyMaterialPurpose.CONFIGURATION_CIPHER) && algorithm != KeyMaterialAlgorithm.AES) {
            throw new IllegalArgumentException("Configuration cipher material must use AES");
        }
        if (algorithm == KeyMaterialAlgorithm.AES
                && !purposes.equals(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER))) {
            throw new IllegalArgumentException("AES material is only valid for configuration ciphers");
        }
    }

    public KeyPair keyPair() throws GeneralSecurityException {
        if (!(content instanceof KeyStore.PrivateKeyEntry key)) {
            throw new GeneralSecurityException("Private key not found: " + id);
        }
        return new KeyPair(key.getCertificate().getPublicKey(), key.getPrivateKey());
    }

    public PublicKey publicKey() throws GeneralSecurityException {
        if (content instanceof KeyStore.TrustedCertificateEntry trusted) {
            return trusted.getTrustedCertificate().getPublicKey();
        }
        return keyPair().getPublic();
    }

    private List<X509Certificate> storedChain() throws GeneralSecurityException {
        if (!(content instanceof KeyStore.PrivateKeyEntry key)) {
            throw new GeneralSecurityException("Certificate chain not found: " + id);
        }
        return CertificateIdentity.requireX509Chain(Arrays.asList(key.getCertificateChain()));
    }

    public List<X509Certificate> certificateChain() throws GeneralSecurityException {
        List<X509Certificate> chain = storedChain();
        if (chain.size() > 1 && CertificateIdentity.isSelfSigned(chain.getLast())) {
            return List.copyOf(chain.subList(0, chain.size() - 1));
        }
        return chain;
    }

    public Optional<List<X509Certificate>> issuedCertificateChain() throws GeneralSecurityException {
        List<X509Certificate> chain = certificateChain();
        return isStorageChain(chain) ? Optional.empty() : Optional.of(chain);
    }

    private static boolean isStorageChain(List<X509Certificate> chain) throws GeneralSecurityException {
        return chain.size() == 1 && CertificateIdentity.isStorageCertificate(chain.getFirst());
    }

    public X509Certificate trustedCertificate() throws GeneralSecurityException {
        if (!(content instanceof KeyStore.TrustedCertificateEntry trusted)
                || !(trusted.getTrustedCertificate() instanceof X509Certificate certificate)) {
            throw new GeneralSecurityException("Trusted certificate not found: " + id);
        }
        return certificate;
    }
}
