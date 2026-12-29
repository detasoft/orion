package pro.deta.orion.keymaterial;

import pro.deta.orion.keymaterial.KeyMaterialRepository.Entry;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The entries one call appends to one store revision. Reads see the revision followed by these entries;
 * commit appends them in a single write, which fails if the store moved on since the revision was read.
 */
final class KeyMaterialChange {
    private final KeyMaterialRepository repository;
    private final VcRevision base;
    private final List<Entry> additions = new ArrayList<>();
    private final KeyMaterialRepository.View view;

    KeyMaterialChange(KeyMaterialRepository repository, VcRevision base, KeyStore snapshot) {
        this.repository = repository;
        this.base = base;
        this.view = repository.view(snapshot, additions);
    }

    KeyMaterialEntry read(KeyMaterialId id) throws GeneralSecurityException {
        return repository.describe(view.require(id));
    }

    boolean contains(String alias) throws GeneralSecurityException {
        return view.find(alias).isPresent();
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

    /** Generates the first version of a new alias. */
    KeyMaterialId generate(String alias, KeySpec spec) throws GeneralSecurityException {
        String name = requireNewAlias(alias);
        return add(name, prepareKey(name, KeyMaterialDescriptor.of(spec), spec.size()));
    }

    /** Checks an existing version against the request, or generates version 1 of a new alias. */
    KeyMaterialId prepare(KeyRequest request) throws GeneralSecurityException {
        KeyMaterialId id = request.id();
        KeySpec spec = request.spec();
        if (view.known(id.alias())) {
            repository.requireMatches(id.alias(), read(id), spec.purposes(), spec.algorithm());
            return id;
        }
        if (id.version() != 1) throw new GeneralSecurityException("Key material version not found: " + id);
        return generate(id.alias(), spec);
    }

    /** Imports the first version of a new alias. */
    KeyMaterialId add(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            Object material) throws GeneralSecurityException {
        KeyMaterialRepository.requireMaterial(alias, purposes == null ? null : Set.copyOf(purposes), algorithm);
        String name = requireNewAlias(alias);
        return add(name, prepare(name, KeyMaterialDescriptor.imported(purposes, algorithm), material));
    }

    /** Generates the next version; a null spec repeats the stored one, with the size replaced when given. */
    KeyMaterialId rotate(KeyMaterialId expected, KeySpec spec,
            OptionalInt size) throws GeneralSecurityException {
        KeyMaterialEntry current = requireLatest(expected);
        requireNoIssuedChain(current);
        KeySpec next = spec != null ? spec : current.descriptor().spec(size);
        if (!next.purposes().equals(current.purposes())) {
            throw new IllegalArgumentException("Key material purposes cannot change; use a new alias");
        }
        Kind.of(next.purposes(), next.algorithm()).require(Kind.of(current.purposes(), current.algorithm()));
        return add(expected.alias(), keepAttributes(current,
                prepareKey(expected.alias(), KeyMaterialDescriptor.of(next), next.size())));
    }

    /** Imports the next version with the purposes and algorithm of the current one. */
    KeyMaterialId rotate(KeyMaterialId expected, Object material) throws GeneralSecurityException {
        KeyMaterialEntry current = requireLatest(expected);
        requireNoIssuedChain(current);
        KeyMaterialDescriptor descriptor = KeyMaterialDescriptor.imported(current.purposes(),
                current.algorithm());
        return add(expected.alias(), keepAttributes(current, prepare(expected.alias(), descriptor, material)));
    }

    /** Appends a copy of an existing key pair carrying an issued chain; its descriptor is kept unchanged. */
    KeyMaterialId installCertificateChain(KeyMaterialId identity, List<X509Certificate> chain,
            Optional<KeyMaterialId> issuer) throws GeneralSecurityException {
        KeyMaterialEntry existing = read(identity);
        requireChainHolder(existing);
        KeyPair keyPair = existing.keyPair();
        CertificateIdentity.validateCertificateChain(chain, keyPair.getPublic(), issuerCertificate(issuer));
        return add(identity.alias(), keepAttributes(existing,
                prepareCertificateChain(identity.alias(), existing.descriptor(), keyPair, chain)));
    }

    /** Appends the next version of an identity: a new key pair together with the chain issued for it. */
    KeyMaterialId rotateCertificateChain(KeyMaterialId expected, KeyPair keyPair, List<X509Certificate> chain,
            Optional<KeyMaterialId> issuer) throws GeneralSecurityException {
        KeyMaterialEntry current = requireLatest(expected);
        requireChainHolder(current);
        if (keyPair == null || keyPair.getPublic() == null || keyPair.getPrivate() == null) {
            throw new IllegalArgumentException("Key pair must include public and private keys");
        }
        CertificateIdentity.validateCertificateChain(chain, keyPair.getPublic(), issuerCertificate(issuer));
        KeyMaterialRepository.requireAlgorithm(expected.alias(), current.algorithm(),
                keyPair.getPrivate().getAlgorithm());
        KeyMaterialDescriptor descriptor = KeyMaterialDescriptor.imported(current.purposes(),
                current.algorithm());
        return add(expected.alias(), keepAttributes(current,
                prepareCertificateChain(expected.alias(), descriptor, keyPair, chain)));
    }

    /** Reuses an unchanged root, including a previous write followed by a failed chain installation. */
    KeyMaterialId trustAnchor(KeyMaterialId id, X509Certificate certificate) throws GeneralSecurityException {
        if (view.known(id.alias())) {
            if (read(id).trustedCertificate().equals(certificate)) return id;
            Entry latest = view.find(id.alias()).orElseThrow();
            if (latest.version() != id.version()
                    && repository.describe(latest).trustedCertificate().equals(certificate)) {
                return new KeyMaterialId(id.alias(), latest.version());
            }
            return rotate(id, certificate);
        }
        if (id.version() != 1) throw new GeneralSecurityException("Key material version not found: " + id);
        return add(id.alias(), Set.of(KeyMaterialPurpose.TRUST_ANCHOR),
                KeyMaterialAlgorithm.fromKeyAlgorithm(certificate.getPublicKey().getAlgorithm()), certificate);
    }

    /** Deletes one version; other versions of the alias stay usable. */
    void delete(KeyMaterialId id) throws GeneralSecurityException {
        Entry existing = view.require(id);
        repository.describe(existing);
        markDeleted(existing);
    }

    /** Deletes every live version of the alias. */
    void delete(String alias) throws GeneralSecurityException {
        Entry latest = view.find(alias).orElse(null);
        if (latest == null) view.require(new KeyMaterialId(alias, 1));
        while (latest != null) {
            repository.describe(latest);
            markDeleted(latest);
            latest = view.find(alias).orElse(null);
        }
    }

    boolean isEmpty() {
        return additions.isEmpty();
    }

    VcRevision.Stored commit() throws IOException {
        return repository.commit(base, List.copyOf(additions), VcChangeDescription.EMPTY);
    }

    private void markDeleted(Entry existing) {
        additions.add(new Entry(existing.alias(), existing.entry(), existing.version(), true));
    }

    private KeyMaterialEntry requireLatest(KeyMaterialId expected) throws GeneralSecurityException {
        KeyMaterialEntry current = read(expected);
        Entry latest = view.find(expected.alias()).orElseThrow();
        if (latest.version() != expected.version()) {
            throw new GeneralSecurityException("Key material version is not the latest: " + expected);
        }
        return current;
    }

    /** A new version of an identity without its chain would leave HTTPS without a certificate to serve. */
    private static void requireNoIssuedChain(KeyMaterialEntry current) {
        if (current.purposes().contains(KeyMaterialPurpose.TLS_IDENTITY)) {
            throw new IllegalArgumentException("TLS identities rotate together with their issued chain");
        }
    }

    private static void requireChainHolder(KeyMaterialEntry existing) {
        if (existing.purposes().contains(KeyMaterialPurpose.TRUST_ANCHOR)
                || (!existing.purposes().contains(KeyMaterialPurpose.TLS_IDENTITY)
                        && !existing.purposes().contains(KeyMaterialPurpose.CERTIFICATE_AUTHORITY))) {
            throw new IllegalArgumentException("Certificate chains require TLS identity or CA material");
        }
    }

    private Optional<X509Certificate> issuerCertificate(Optional<KeyMaterialId> issuer)
            throws GeneralSecurityException {
        if (issuer == null) throw new IllegalArgumentException("Issuer optional must not be null");
        if (issuer.isEmpty()) return Optional.empty();
        KeyMaterialEntry trusted = read(issuer.orElseThrow());
        if (!trusted.purposes().contains(KeyMaterialPurpose.TRUST_ANCHOR)) {
            throw new IllegalArgumentException("Issuer must have TRUST_ANCHOR purpose");
        }
        return Optional.of(trusted.trustedCertificate());
    }

    private String requireNewAlias(String alias) throws GeneralSecurityException {
        String normalized = new KeyMaterialId(alias, 1).alias();
        if (view.known(normalized)) throw new IllegalArgumentException("Key material name already exists");
        return normalized;
    }

    KeyMaterialId add(String alias, KeyStore.Entry entry) throws GeneralSecurityException {
        long next = view.nextVersion(alias);
        additions.add(new Entry(alias, entry, next, false));
        return new KeyMaterialId(alias, next);
    }

    /** Keeps the attributes of the replaced version except its descriptor, which the new entry decides. */
    private static KeyStore.Entry keepAttributes(KeyMaterialEntry current, KeyStore.Entry prepared)
            throws GeneralSecurityException {
        Set<KeyStore.Entry.Attribute> attributes = new HashSet<>(prepared.getAttributes());
        for (KeyStore.Entry.Attribute attribute : current.content().getAttributes()) {
            if (!KeyMaterialRepository.DESCRIPTOR_ATTRIBUTE_OID.equals(attribute.getName())) {
                attributes.add(attribute);
            }
        }
        return KeyMaterialRepository.withAttributes(prepared, attributes);
    }

    private KeyStore.Entry prepare(String alias, KeyMaterialDescriptor descriptor, Object material)
            throws GeneralSecurityException {
        Kind kind = Kind.of(descriptor.purposes(), descriptor.algorithm());
        return switch (material) {
            case KeyPair pair -> {
                kind.require(Kind.KEY_PAIR);
                yield preparePrivateKey(alias, descriptor, pair);
            }
            case SecretKey key -> {
                kind.require(Kind.SECRET_KEY);
                yield prepareSecretKey(alias, descriptor, key);
            }
            case X509Certificate certificate -> {
                kind.require(Kind.TRUSTED_CERTIFICATE);
                yield prepareTrustedCertificate(alias, descriptor, certificate);
            }
            case null -> throw new IllegalArgumentException("Key material must not be null");
            default -> throw new IllegalArgumentException("Unsupported key material: " + material.getClass());
        };
    }

    private KeyStore.Entry prepareKey(String alias, KeyMaterialDescriptor descriptor, int keySize)
            throws GeneralSecurityException {
        KeyMaterialAlgorithm algorithm = descriptor.algorithm();
        if (Kind.of(descriptor.purposes(), algorithm) == Kind.SECRET_KEY) {
            KeyGenerator generator = KeyGenerator.getInstance(algorithm.keyAlgorithm());
            generator.init(keySize);
            return prepareSecretKey(alias, descriptor, generator.generateKey());
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm.keyAlgorithm());
        if (keySize > 0) generator.initialize(keySize);
        return preparePrivateKey(alias, descriptor, generator.generateKeyPair());
    }

    private KeyStore.PrivateKeyEntry preparePrivateKey(String alias, KeyMaterialDescriptor descriptor,
            KeyPair pair) throws GeneralSecurityException {
        if (pair.getPrivate() == null || pair.getPublic() == null) {
            throw new IllegalArgumentException("Key pair must include public and private keys");
        }
        KeyMaterialRepository.requireAlgorithm(alias, descriptor.algorithm(), pair.getPrivate().getAlgorithm());
        KeyMaterialRepository.requireAlgorithm(alias, descriptor.algorithm(), pair.getPublic().getAlgorithm());
        X509Certificate certificate = repository.storageCertificateFactory().create(
                alias, formatPurposes(descriptor.purposes()), descriptor.algorithm(), pair);
        return prepareCertificateChain(alias, descriptor, pair, List.of(certificate));
    }

    private static KeyStore.PrivateKeyEntry prepareCertificateChain(String alias,
            KeyMaterialDescriptor descriptor,
            KeyPair pair, List<? extends Certificate> chain) throws GeneralSecurityException {
        Certificate[] certificates = requireCertificateChain(chain);
        requireMatchingLeaf(alias, pair, certificates);
        return new KeyStore.PrivateKeyEntry(pair.getPrivate(), certificates, Set.of(descriptor.attribute()));
    }

    private static KeyStore.SecretKeyEntry prepareSecretKey(String alias, KeyMaterialDescriptor descriptor,
            SecretKey key) throws GeneralSecurityException {
        KeyMaterialRepository.requireAlgorithm(alias, descriptor.algorithm(), key.getAlgorithm());
        Cipher wrappingCipher = Cipher.getInstance(ConfigurationSecretEnvelopeCodec.AES_WRAP);
        wrappingCipher.init(Cipher.WRAP_MODE, key);
        return new KeyStore.SecretKeyEntry(key, Set.of(descriptor.attribute()));
    }

    private static KeyStore.TrustedCertificateEntry prepareTrustedCertificate(String alias,
            KeyMaterialDescriptor descriptor, X509Certificate certificate) throws GeneralSecurityException {
        if (certificate.getBasicConstraints() < 0) {
            throw new GeneralSecurityException("Trusted certificate must be a certificate authority");
        }
        certificate.checkValidity();
        KeyMaterialRepository.requireAlgorithm(alias, descriptor.algorithm(),
                certificate.getPublicKey().getAlgorithm());
        return new KeyStore.TrustedCertificateEntry(certificate, Set.of(descriptor.attribute()));
    }

    private static String formatPurposes(Set<KeyMaterialPurpose> purposes) {
        StringBuilder encoded = new StringBuilder();
        for (KeyMaterialPurpose purpose : KeyMaterialPurpose.values()) {
            if (!purposes.contains(purpose)) continue;
            if (!encoded.isEmpty()) encoded.append(',');
            encoded.append(purpose.name());
        }
        return encoded.toString();
    }

    private static void requireMatchingLeaf(String alias, KeyPair keyPair, Certificate[] certificateChain)
            throws GeneralSecurityException {
        if (keyPair == null || keyPair.getPrivate() == null || keyPair.getPublic() == null) {
            throw new IllegalArgumentException("Key pair must include public and private keys");
        }
        if (!publicKeysMatch(keyPair.getPublic(), certificateChain[0].getPublicKey())) {
            throw new GeneralSecurityException(
                    "Certificate public key does not match private key alias: " + alias);
        }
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
        if (expected == null || actual == null) return false;
        byte[] expectedEncoded = expected.getEncoded();
        byte[] actualEncoded = actual.getEncoded();
        if (expectedEncoded != null && actualEncoded != null) {
            return expected.getAlgorithm().equals(actual.getAlgorithm())
                    && Arrays.equals(expectedEncoded, actualEncoded);
        }
        return expected.equals(actual);
    }
}
