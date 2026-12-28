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
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

/** Prepares append-only changes on a private copy of one revision; deletion appends a marked entry. */
public final class KeyMaterialOperation extends VcResource<KeyMaterialOperation>.VcOperation {
    private final KeyMaterialRepository repository;
    private KeyStore snapshot;
    /** The repository's accepted store, read in place and copied before the first change. */
    private boolean shared;
    private final Set<String> changedAliases = new HashSet<>();

    KeyMaterialOperation(KeyMaterialRepository repository, VcRevision base, KeyStore snapshot, boolean shared) {
        repository.super(base);
        this.repository = repository;
        this.snapshot = snapshot;
        this.shared = shared;
    }

    public synchronized KeyMaterialEntry read(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        return repository.describe(requireEntry(id));
    }

    public synchronized boolean contains(String alias) throws GeneralSecurityException {
        requireOpen();
        return find(alias) != null;
    }

    public synchronized void require(KeyMaterialId id, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm) throws GeneralSecurityException {
        repository.requireMatches(id.alias(), read(id), purposes, algorithm);
    }

    /** Starts a new alias; an invalid combination of purposes and algorithm is rejected here. */
    public Draft material(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm) {
        return new Draft(alias, purposes, algorithm, null);
    }

    /** What an entry stores, decided once from its purposes and algorithm. */
    enum Kind {
        SECRET_KEY, KEY_PAIR, TRUSTED_CERTIFICATE;

        static Kind of(Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm) {
            if (algorithm == KeyMaterialAlgorithm.AES) return SECRET_KEY;
            return purposes.contains(KeyMaterialPurpose.TRUST_ANCHOR) ? TRUSTED_CERTIFICATE : KEY_PAIR;
        }

        void require(Kind expected) {
            if (this == expected) return;
            throw new IllegalArgumentException(switch (expected) {
                case SECRET_KEY -> "Secret key material must be an AES configuration cipher";
                case TRUSTED_CERTIFICATE -> "Trusted certificates require TRUST_ANCHOR purpose";
                case KEY_PAIR -> this == TRUSTED_CERTIFICATE
                        ? "Trust anchors cannot be private key material"
                        : "Private key material cannot use AES";
            });
        }
    }

    /** Starts the next version of an existing key, keeping its purposes, algorithm and stored attributes. */
    public Draft material(KeyMaterialId id) {
        return new Draft(null, null, null, Objects.requireNonNull(id, "id"));
    }

    /**
     * One key to add to this operation. A new alias is validated when the draft is created;
     * the next version of an existing key takes its kind from that key when content is supplied.
     */
    public final class Draft {
        private final String alias;
        private final Set<KeyMaterialPurpose> purposes;
        private final KeyMaterialAlgorithm algorithm;
        private final Kind kind;
        private final KeyMaterialId source;

        private Draft(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
                KeyMaterialId source) {
            this.source = source;
            if (source != null) {
                this.alias = null;
                this.purposes = null;
                this.algorithm = null;
                this.kind = null;
                return;
            }
            this.alias = new KeyMaterialId(alias, 1).alias();
            this.purposes = purposes == null ? null : Set.copyOf(purposes);
            this.algorithm = algorithm;
            KeyMaterialRepository.requireMaterial(this.alias, this.purposes, algorithm);
            this.kind = Kind.of(this.purposes, algorithm);
        }

        /** Generates a key for a new alias; an existing alias that matches is returned unchanged. */
        public KeyMaterialId generate(int keySize) throws GeneralSecurityException {
            synchronized (KeyMaterialOperation.this) {
                requireOpen();
                if (source != null) throw new IllegalArgumentException("Generated material requires a new alias");
                if (kind == Kind.TRUSTED_CERTIFICATE) {
                    throw new IllegalArgumentException("Trust anchors cannot be private key material");
                }
                KeyMaterialId id = new KeyMaterialId(alias, 1);
                Entry latest = find(id.alias());
                if (latest != null) {
                    repository.requireMatches(id.alias(), repository.describe(latest), purposes, algorithm);
                    return new KeyMaterialId(id.alias(), latest.version());
                }
                if (repository.known(snapshot, id.alias())) requireEntry(id);
                return add(id.alias(), prepareKey(id.alias(), purposes, algorithm, kind, keySize));
            }
        }

        public KeyMaterialId keyPair(KeyPair keyPair) throws GeneralSecurityException {
            synchronized (KeyMaterialOperation.this) {
                Target target = target(Kind.KEY_PAIR);
                return store(target, preparePrivateKey(target.alias(), target.purposes(), target.algorithm(),
                        keyPair));
            }
        }

        /** Imports an RSA private key from PEM or JWK text and clears the input whatever the outcome. */
        public KeyMaterialId keyPair(char[] privateKeyPem) throws GeneralSecurityException {
            try {
                synchronized (KeyMaterialOperation.this) {
                    requireOpen();
                    if (privateKeyPem == null || privateKeyPem.length == 0) {
                        throw new IllegalArgumentException("Private key input must not be empty");
                    }
                    Target target = target(Kind.KEY_PAIR);
                    if (target.algorithm() != KeyMaterialAlgorithm.RSA) {
                        throw new IllegalArgumentException("PEM and JWK import requires RSA material");
                    }
                    return store(target, preparePrivateKey(target.alias(), target.purposes(), target.algorithm(),
                            OrionKeyMaterial.readRsaPrivateKey(privateKeyPem)));
                }
            } finally {
                if (privateKeyPem != null) Arrays.fill(privateKeyPem, '\0');
            }
        }

        public KeyMaterialId secretKey(SecretKey key) throws GeneralSecurityException {
            synchronized (KeyMaterialOperation.this) {
                Target target = target(Kind.SECRET_KEY);
                return store(target, prepareSecretKey(target.alias(), target.purposes(), target.algorithm(), key));
            }
        }

        public KeyMaterialId trustedCertificate(X509Certificate certificate) throws GeneralSecurityException {
            synchronized (KeyMaterialOperation.this) {
                Target target = target(Kind.TRUSTED_CERTIFICATE);
                return store(target, prepareTrustedCertificate(target.alias(), target.purposes(),
                        target.algorithm(), certificate));
            }
        }

        /** Installs an issued chain on the exact version this draft started from. */
        public KeyMaterialId certificateChain(List<? extends Certificate> chain, Optional<KeyMaterialId> issuer)
                throws GeneralSecurityException {
            synchronized (KeyMaterialOperation.this) {
                requireOpen();
                if (source == null) {
                    throw new IllegalArgumentException("Certificate chains require existing key material");
                }
                KeyMaterialEntry existing = repository.describe(requireEntry(source));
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
                return store(new Target(source.alias(), existing.purposes(), existing.algorithm(),
                        existing.content().getAttributes()), prepareCertificateChain(source.alias(),
                        existing.purposes(), existing.algorithm(), keyPair, certificates));
            }
        }

        private Target target(Kind expected) throws GeneralSecurityException {
            requireOpen();
            if (source == null) {
                kind.require(expected);
                return new Target(requireNewAlias(alias), purposes, algorithm, null);
            }
            KeyMaterialEntry existing = repository.describe(requireEntry(source));
            Kind.of(existing.purposes(), existing.algorithm()).require(expected);
            return new Target(source.alias(), existing.purposes(), existing.algorithm(),
                    existing.content().getAttributes());
        }
    }

    /** Where prepared content goes; attributes are those of the replaced version, or null for a new alias. */
    private record Target(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            Set<KeyStore.Entry.Attribute> attributes) {}

    private KeyMaterialId store(Target target, KeyStore.Entry prepared) throws GeneralSecurityException {
        KeyStore.Entry entry = target.attributes() == null
                ? prepared : KeyMaterialRepository.withAttributes(prepared, target.attributes());
        return add(target.alias(), entry);
    }

    /** Deletes one version; other versions of the alias stay usable. */
    public synchronized void delete(KeyMaterialId id) throws GeneralSecurityException {
        requireOpen();
        Entry existing = requireEntry(id);
        repository.describe(existing);
        markDeleted(existing);
    }

    /** Deletes every live version of the alias. */
    public synchronized void delete(String alias) throws GeneralSecurityException {
        requireOpen();
        Entry latest = find(alias);
        if (latest == null) requireEntry(new KeyMaterialId(alias, 1));
        while (latest != null) {
            repository.describe(latest);
            markDeleted(latest);
            latest = find(alias);
        }
    }

    private void markDeleted(Entry existing) throws GeneralSecurityException {
        repository.append(writable(), new Entry(existing.alias(), existing.entry(), existing.version(), true));
        changedAliases.add(existing.alias());
    }

    @Override
    protected synchronized VcRevision.Stored commitChanges(VcChangeDescription description)
            throws IOException {
        requireOpen();
        VcRevision.Stored committed = repository.commit(revision(), snapshot, changedAliases, description);
        changedAliases.clear();
        return committed;
    }

    @Override
    public synchronized void close() {
        if (snapshot == null) return;
        changedAliases.clear();
        snapshot = null;
    }

    private Entry find(String alias) throws GeneralSecurityException {
        return repository.find(snapshot, alias).orElse(null);
    }

    private Entry requireEntry(KeyMaterialId id) throws GeneralSecurityException {
        return repository.require(snapshot, id);
    }

    private String requireNewAlias(String alias) throws GeneralSecurityException {
        String normalized = new KeyMaterialId(alias, 1).alias();
        if (repository.known(snapshot, normalized)) {
            throw new IllegalArgumentException("Key material name already exists");
        }
        return normalized;
    }

    KeyMaterialId add(String alias, KeyStore.Entry entry) throws GeneralSecurityException {
        long next = repository.nextVersion(snapshot, alias);
        repository.append(writable(), new Entry(alias, entry, next, false));
        changedAliases.add(alias);
        return new KeyMaterialId(alias, next);
    }

    private KeyStore writable() throws GeneralSecurityException {
        if (shared) {
            snapshot = repository.copy(snapshot);
            shared = false;
        }
        return snapshot;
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

    private KeyStore.Entry prepareKey(String alias, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, Kind kind, int keySize) throws GeneralSecurityException {
        if (kind == Kind.SECRET_KEY) {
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
        if (pair == null || pair.getPrivate() == null || pair.getPublic() == null) {
            throw new IllegalArgumentException("Key pair must include public and private keys");
        }
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, pair.getPrivate().getAlgorithm());
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, pair.getPublic().getAlgorithm());
        X509Certificate certificate = repository.storageCertificateFactory().create(
                alias, formatPurposes(purposes), algorithm, pair);
        return prepareCertificateChain(alias, purposes, algorithm, pair, List.of(certificate));
    }

    private KeyStore.PrivateKeyEntry prepareCertificateChain(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, KeyPair pair,
            List<? extends Certificate> chain) throws GeneralSecurityException {
        Certificate[] certificates = requireCertificateChain(chain);
        requireMatchingLeaf(alias, pair, certificates);
        return new KeyStore.PrivateKeyEntry(pair.getPrivate(), certificates, materialAttributes(purposes, algorithm));
    }

    private KeyStore.SecretKeyEntry prepareSecretKey(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm, SecretKey key)
            throws GeneralSecurityException {
        if (key == null) throw new IllegalArgumentException("Secret key must not be null");
        KeyMaterialRepository.requireAlgorithm(alias, algorithm, key.getAlgorithm());
        Cipher wrappingCipher = Cipher.getInstance(ConfigurationSecretEnvelopeCodec.AES_WRAP);
        wrappingCipher.init(Cipher.WRAP_MODE, key);
        return new KeyStore.SecretKeyEntry(key, materialAttributes(purposes, algorithm));
    }

    private KeyStore.TrustedCertificateEntry prepareTrustedCertificate(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            X509Certificate certificate) throws GeneralSecurityException {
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
