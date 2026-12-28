package pro.deta.orion.keymaterial;

import pro.deta.orion.keymaterial.KeyMaterialRepository.Entry;
import pro.deta.orion.storage.BlobStorage.BlobStorageOperations;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.VcChangeDescription;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import java.io.IOException;
import pro.deta.orion.util.VcResource;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PKCS12Attribute;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

/** Reads and prepares append-only changes against one opened source snapshot; deletion appends a marked entry. */
public final class KeyMaterialOperation extends VcResource<KeyMaterialOperation>.VcOperation {
    private final KeyMaterialRepository repository;
    private final BlobStorageOperations source;
    private final boolean sourceMissing;
    private KeyStore snapshot;
    private final Set<String> changedAliases = new HashSet<>();

    KeyMaterialOperation(KeyMaterialRepository repository, BlobStorageOperations source,
            KeyStore snapshot, boolean sourceMissing) {
        repository.super(source.revision());
        this.repository = repository;
        this.source = source;
        this.snapshot = snapshot;
        this.sourceMissing = sourceMissing;
    }

    public boolean sourceMissing() {
        return sourceMissing;
    }

    public synchronized KeyMaterialEntry read(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        return repository.describe(requireEntry(id));
    }

    public synchronized boolean contains(String alias) throws GeneralSecurityException {
        requireOpen();
        Entry entry = find(alias);
        return entry != null && !entry.deleted();
    }

    public synchronized void require(KeyMaterialId id, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) throws GeneralSecurityException {
        KeyMaterialEntry entry = read(id);
        repository.validatePrepared(id.alias(), entry.content(), purposes, algorithm);
    }

    public synchronized KeyMaterialId generateKey(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, int keySize) throws GeneralSecurityException {
        requireOpen();
        KeyMaterialId id = new KeyMaterialId(alias, 1);
        if (find(id.alias()) != null) {
            Entry selected = requireEntry(id);
            repository.validatePrepared(id.alias(), selected.entry(), purposes, algorithm);
            return id;
        }
        return add(id.alias(), prepareKey(id.alias(), purposes, algorithm, keySize), false);
    }

    public synchronized KeyMaterialId importKey(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, KeyPair keyPair) throws GeneralSecurityException {
        requireOpen();
        alias = requireNewAlias(alias);
        return add(alias, preparePrivateKey(alias, purposes, algorithm, keyPair), false);
    }

    public synchronized KeyMaterialId importKey(KeyMaterialId id, KeyPair keyPair)
            throws GeneralSecurityException {
        requireOpen();
        KeyMaterialEntry existing = repository.describe(requireEntry(id));
        KeyStore.PrivateKeyEntry prepared = preparePrivateKey(id.alias(), existing.purposes(),
                existing.algorithm(), keyPair);
        return add(id.alias(), new KeyStore.PrivateKeyEntry(prepared.getPrivateKey(),
                prepared.getCertificateChain(), existing.content().getAttributes()), false);
    }

    public synchronized KeyMaterialId importKey(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, char[] privateKeyPem) throws GeneralSecurityException {
        try {
            requireOpen();
            if (privateKeyPem == null || privateKeyPem.length == 0) {
                throw new IllegalArgumentException("Private key input must not be empty");
            }
            if (algorithm != KeyMaterialAlgorithm.RSA) {
                throw new IllegalArgumentException("PEM and JWK import requires RSA material");
            }
            return importKey(alias, purposes, algorithm, OrionKeyMaterial.readRsaPrivateKey(privateKeyPem));
        } finally {
            if (privateKeyPem != null) Arrays.fill(privateKeyPem, '\0');
        }
    }

    public synchronized KeyMaterialId importSecretKey(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, SecretKey key) throws GeneralSecurityException {
        requireOpen();
        alias = requireNewAlias(alias);
        return add(alias, prepareSecretKey(alias, purposes, algorithm, key), false);
    }

    public synchronized KeyMaterialId importSecretKey(KeyMaterialId id, SecretKey key)
            throws GeneralSecurityException {
        requireOpen();
        KeyMaterialEntry existing = repository.describe(requireEntry(id));
        KeyStore.SecretKeyEntry prepared = prepareSecretKey(id.alias(), existing.purposes(),
                existing.algorithm(), key);
        return add(id.alias(), new KeyStore.SecretKeyEntry(prepared.getSecretKey(),
                existing.content().getAttributes()), false);
    }

    public synchronized KeyMaterialId setTrustedCertificate(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, X509Certificate certificate) throws GeneralSecurityException {
        requireOpen();
        alias = requireNewAlias(alias);
        return add(alias, prepareTrustedCertificate(alias, purposes, algorithm, certificate), false);
    }

    public synchronized KeyMaterialId setTrustedCertificate(KeyMaterialId id, X509Certificate certificate)
            throws GeneralSecurityException {
        requireOpen();
        KeyMaterialEntry existing = repository.describe(requireEntry(id));
        prepareTrustedCertificate(id.alias(), existing.purposes(), existing.algorithm(), certificate);
        return add(id.alias(), new KeyStore.TrustedCertificateEntry(certificate,
                existing.content().getAttributes()), false);
    }

    public synchronized KeyMaterialId installCertificateChain(KeyMaterialId identity,
            List<? extends Certificate> chain, Optional<KeyMaterialId> issuer) throws GeneralSecurityException {
        requireOpen();
        KeyMaterialEntry existing = repository.describe(requireEntry(identity));
        if (existing.purposes().contains(KeyMaterialPurpose.TRUST_ANCHOR)
                || (!existing.purposes().contains(KeyMaterialPurpose.TLS_IDENTITY)
                        && !existing.purposes().contains(KeyMaterialPurpose.CERTIFICATE_AUTHORITY))) {
            throw new IllegalArgumentException("Certificate chains require TLS identity or CA material");
        }
        if (issuer == null) throw new IllegalArgumentException("Issuer optional must not be null");
        Optional<X509Certificate> root = Optional.empty();
        if (issuer.isPresent()) {
            KeyMaterialEntry trusted = repository.describe(requireEntry(issuer.orElseThrow()));
            if (!trusted.purposes().contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
                throw new IllegalArgumentException("Issuer must have TRUST_ANCHOR purpose");
            }
            root = Optional.of(trusted.trustedCertificate());
        }
        List<X509Certificate> certificates = CertificateIdentity.requireX509Chain(chain);
        KeyPair keyPair = existing.keyPair();
        CertificateIdentity.validateCertificateChain(certificates, keyPair.getPublic(), root);
        KeyStore.PrivateKeyEntry prepared = prepareCertificateChain(identity.alias(), existing.purposes(),
                existing.algorithm(), keyPair, certificates);
        return add(identity.alias(), new KeyStore.PrivateKeyEntry(prepared.getPrivateKey(),
                prepared.getCertificateChain(), existing.content().getAttributes()), false);
    }

    public synchronized KeyMaterialId delete(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        Entry existing = requireEntry(id);
        repository.describe(existing);
        return add(existing.alias(), existing.entry(), true);
    }

    @Override
    protected synchronized VcRevision.Stored commitChanges(VcChangeDescription description)
            throws IOException {
        requireOpen();
        VcRevision.Stored committed = repository.commit(source, snapshot, changedAliases, description);
        changedAliases.clear();
        return committed;
    }

    @Override
    public synchronized void close() {
        if (snapshot == null) return;
        changedAliases.clear();
        snapshot = null;
        source.close();
    }

    private Entry find(String alias) throws GeneralSecurityException {
        return repository.find(snapshot, alias).orElse(null);
    }

    private Entry requireEntry(KeyMaterialId id) throws GeneralSecurityException {
        Entry latest = find(id.alias());
        if (latest != null) requireAvailable(latest);
        Entry entry = repository.find(snapshot, id).orElse(null);
        if (entry == null) throw new GeneralSecurityException("Key material version not found: " + id);
        requireAvailable(entry);
        return entry;
    }

    private String requireNewAlias(String alias) throws GeneralSecurityException {
        String normalized = new KeyMaterialId(alias, 1).alias();
        if (find(normalized) != null) throw new IllegalArgumentException("Key material name already exists");
        return normalized;
    }

    private void requireAvailable(Entry addition) throws GeneralSecurityException {
        if (addition.deleted()) throw new GeneralSecurityException("Key material is deleted: " + addition.alias());
    }

    KeyMaterialId add(String alias, KeyStore.Entry entry, boolean deleted)
            throws GeneralSecurityException {
        Entry previous = find(alias);
        long next = previous == null ? 1 : Math.incrementExact(previous.version());
        repository.append(snapshot, new Entry(alias, entry, next, deleted));
        changedAliases.add(alias);
        return new KeyMaterialId(alias, next);
    }

    private void requireOpen() {
        if (snapshot == null) throw new IllegalStateException("Key material operation is closed");
        repository.requireOpen();
    }

    private static void requireMatchingLeaf(
            String alias,
            KeyPair keyPair,
            Certificate[] certificateChain) throws GeneralSecurityException {
        if (keyPair == null || keyPair.getPrivate() == null || keyPair.getPublic() == null) {
            throw new IllegalArgumentException("Key pair must include public and private keys");
        }
        if (certificateChain == null || certificateChain.length == 0) {
            throw new IllegalArgumentException("Certificate chain must not be empty");
        }
        if (!publicKeysMatch(keyPair.getPublic(), certificateChain[0].getPublicKey())) {
            throw new GeneralSecurityException(
                    "Certificate public key does not match private key alias: " + alias);
        }
    }

    private KeyStore.Entry prepareKey(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, int keySize)
            throws GeneralSecurityException {
        KeyMaterialRepository.requireMaterial(alias, purposes, algorithm);
        if (purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            throw new IllegalArgumentException("Trust anchors cannot be private key material");
        }
        if (algorithm == KeyMaterialAlgorithm.AES) {
            if (keySize < 1) throw new IllegalArgumentException("Secret key size must be positive");
            KeyGenerator generator = KeyGenerator.getInstance(algorithm.keyAlgorithm());
            generator.init(keySize);
            return prepareSecretKey(alias, purposes, algorithm, generator.generateKey());
        }
        if (keySize < 0) throw new IllegalArgumentException("Key size must not be negative");
        KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm.keyAlgorithm());
        if (keySize > 0) generator.initialize(keySize);
        return preparePrivateKey(alias, purposes, algorithm, generator.generateKeyPair());
    }

    private KeyStore.PrivateKeyEntry preparePrivateKey(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, KeyPair pair)
            throws GeneralSecurityException {
        KeyMaterialRepository.requireMaterial(alias, purposes, algorithm);
        if (purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            throw new IllegalArgumentException("Trust anchors cannot be private key material");
        }
        if (algorithm == KeyMaterialAlgorithm.AES) {
            throw new IllegalArgumentException("Private key material cannot use AES");
        }
        if (pair == null || pair.getPrivate() == null || pair.getPublic() == null) {
            throw new IllegalArgumentException("Key pair must include public and private keys");
        }
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, pair.getPrivate().getAlgorithm());
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, pair.getPublic().getAlgorithm());
        X509Certificate certificate = repository.storageCertificateFactory().create(
                alias, formatPurposes(purposes), pair);
        return prepareCertificateChain(alias, purposes, algorithm, pair, List.of(certificate));
    }

    private KeyStore.PrivateKeyEntry prepareCertificateChain(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, KeyPair pair,
            List<? extends Certificate> chain) throws GeneralSecurityException {
        KeyMaterialRepository.requireMaterial(alias, purposes, algorithm);
        if (purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            throw new IllegalArgumentException("Trust anchors cannot be private key material");
        }
        Certificate[] certificates = requireCertificateChain(chain);
        requireMatchingLeaf(alias, pair, certificates);
        return new KeyStore.PrivateKeyEntry(pair.getPrivate(), certificates, materialAttributes(purposes, algorithm));
    }

    private KeyStore.SecretKeyEntry prepareSecretKey(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, SecretKey key)
            throws GeneralSecurityException {
        KeyMaterialRepository.requireMaterial(alias, purposes, algorithm);
        if (!purposes.contains(KeyMaterialPurpose.CONFIGURATION_CIPHER)) {
            throw new IllegalArgumentException("Secret key material must be an AES configuration cipher");
        }
        if (key == null) throw new IllegalArgumentException("Secret key must not be null");
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, key.getAlgorithm());
        Cipher wrappingCipher = Cipher.getInstance(ConfigurationSecretEnvelopeCodec.AES_WRAP);
        wrappingCipher.init(Cipher.WRAP_MODE, key);
        return new KeyStore.SecretKeyEntry(key, materialAttributes(purposes, algorithm));
    }

    private KeyStore.TrustedCertificateEntry prepareTrustedCertificate(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            X509Certificate certificate) throws GeneralSecurityException {
        KeyMaterialRepository.requireMaterial(alias, purposes, algorithm);
        if (!purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            throw new IllegalArgumentException("Trusted certificates require TRUST_ANCHOR purpose");
        }
        if (certificate == null) throw new IllegalArgumentException("Trusted certificate must not be null");
        if (certificate.getBasicConstraints() < 0) {
            throw new GeneralSecurityException("Trusted certificate must be a certificate authority");
        }
        certificate.checkValidity();
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, certificate.getPublicKey().getAlgorithm());
        return new KeyStore.TrustedCertificateEntry(certificate, materialAttributes(purposes, algorithm));
    }

    private static Set<KeyStore.Entry.Attribute> materialAttributes(Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) {
        String value = formatPurposes(purposes)
                + ";" + algorithm.name();
        return Set.of(new PKCS12Attribute(KeyMaterialRepository.DESCRIPTOR_ATTRIBUTE_OID, value));
    }

    private static String formatPurposes(Set<KeyMaterialPurpose> purposes) {
        StringJoiner encoded = new StringJoiner(",");
        for (KeyMaterialPurpose purpose : KeyMaterialPurpose.values()) {
            if (purposes.contains(purpose)) encoded.add(purpose.name());
        }
        return encoded.toString();
    }

    private static Certificate[] requireCertificateChain(List<? extends Certificate> certificateChain) {
        if (certificateChain == null || certificateChain.isEmpty()) {
            throw new IllegalArgumentException("Certificate chain must not be empty");
        }
        Certificate[] certificates = certificateChain.toArray(Certificate[]::new);
        for (Certificate certificate : certificates) {
            if (certificate == null) {
                throw new IllegalArgumentException("Certificate chain must not contain null certificates");
            }
        }
        return certificates;
    }

    private static boolean publicKeysMatch(PublicKey expected, PublicKey actual) {
        if (expected == null || actual == null) {
            return false;
        }
        byte[] expectedEncoded = expected.getEncoded();
        byte[] actualEncoded = actual.getEncoded();
        if (expectedEncoded != null && actualEncoded != null) {
            return expected.getAlgorithm().equals(actual.getAlgorithm())
                    && Arrays.equals(expectedEncoded, actualEncoded);
        }
        return expected.equals(actual);
    }

}
