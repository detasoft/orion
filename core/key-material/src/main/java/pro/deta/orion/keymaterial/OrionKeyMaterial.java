package pro.deta.orion.keymaterial;

import pro.deta.orion.storage.BlobStorageConflictException;
import pro.deta.orion.util.CheckedFunction;
import pro.deta.orion.util.VcRevision;

import java.util.Set;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;

import java.io.IOException;
import java.io.CharArrayReader;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.RSAPrivateCrtKeySpec;
import java.security.cert.X509Certificate;
import java.util.UUID;
import java.security.cert.Certificate;
import javax.crypto.SecretKey;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.security.KeyStore;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Owns runtime key material and opens isolated read/write operations.
 * The configuration wrapping key is persisted on first seal;
 * a failed material save invalidates this repository so a caller must reopen the durable state before retrying.
 */
public class OrionKeyMaterial implements AutoCloseable {
    private final KeyMaterialRepository repository;

    /** Key material that is not available; used where no store is configured and by test doubles. */
    public OrionKeyMaterial() {
        repository = null;
    }

    private OrionKeyMaterial(KeyMaterialRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    public static OrionKeyMaterial open(KeyMaterialRepository store) {
        return new OrionKeyMaterial(store);
    }

    public void reload(String revision) throws IOException, GeneralSecurityException {
        requireAvailable();
        repository.reload(revision);
    }

    public String revision() {
        requireAvailable();
        return repository.revision();
    }

    /** Generates version 1 of a new alias; an alias with any history is rejected. */
    public KeyMaterialId generate(String alias, KeySpec spec) throws IOException, GeneralSecurityException {
        Objects.requireNonNull(spec, "spec");
        return write(change -> change.generate(alias, spec));
    }

    /**
     * Makes every requested key exist in one write: an existing version must have the spec's purposes and
     * algorithm, the size is used only when a new alias is generated as version 1. Returns the requested ids.
     */
    public List<KeyMaterialId> prepare(List<KeyRequest> requests) throws IOException, GeneralSecurityException {
        List<KeyRequest> required = List.copyOf(requests);
        return write(change -> {
            List<KeyMaterialId> ids = new ArrayList<>();
            for (KeyRequest request : required) ids.add(change.prepare(request));
            return List.copyOf(ids);
        });
    }

    /** Creates the store with the requested keys when it has no file yet; returns whether it wrote one. */
    public boolean initialize(List<KeyRequest> requests) throws IOException, GeneralSecurityException {
        requireAvailable();
        List<KeyRequest> required = List.copyOf(requests);
        Optional<KeyMaterialChange> creation = repository.changeIfMissing();
        if (creation.isEmpty()) return false;
        KeyMaterialChange change = creation.orElseThrow();
        for (KeyRequest request : required) change.prepare(request);
        change.commit();
        return true;
    }

    /** Imports version 1 of a new alias from a key pair, an AES key or a CA certificate. */
    public KeyMaterialId add(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            KeyPair material) throws IOException, GeneralSecurityException {
        return write(change -> change.add(alias, purposes, algorithm, material));
    }

    public KeyMaterialId add(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            SecretKey material) throws IOException, GeneralSecurityException {
        return write(change -> change.add(alias, purposes, algorithm, material));
    }

    public KeyMaterialId add(String alias, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm,
            X509Certificate material) throws IOException, GeneralSecurityException {
        return write(change -> change.add(alias, purposes, algorithm, material));
    }

    /** Imports an RSA private key from PEM or JWK text and clears the input whatever the outcome. */
    public KeyMaterialId addRsaPrivateKey(String alias, Set<KeyMaterialPurpose> purposes, char[] privateKey)
            throws IOException, GeneralSecurityException {
        try {
            if (privateKey == null || privateKey.length == 0) {
                throw new IllegalArgumentException("Private key input must not be empty");
            }
            return write(change -> change.add(alias, purposes, KeyMaterialAlgorithm.RSA,
                    readRsaPrivateKey(privateKey)));
        } finally {
            if (privateKey != null) Arrays.fill(privateKey, '\0');
        }
    }

    /** Generates the next version with the stored spec; fails if the spec was not recorded. */
    public KeyMaterialId rotate(KeyMaterialId expected) throws IOException, GeneralSecurityException {
        return write(change -> change.rotate(expected, null, OptionalInt.empty()));
    }

    /** Generates the next version with the stored purposes and algorithm and the given size. */
    public KeyMaterialId rotate(KeyMaterialId expected, int size) throws IOException, GeneralSecurityException {
        return write(change -> change.rotate(expected, null, OptionalInt.of(size)));
    }

    /** Generates the next version from a full spec; the purposes must stay the same. */
    public KeyMaterialId rotate(KeyMaterialId expected, KeySpec spec) throws IOException,
            GeneralSecurityException {
        Objects.requireNonNull(spec, "spec");
        return write(change -> change.rotate(expected, spec, OptionalInt.empty()));
    }

    /** Imports the next version; the expected id must be the latest live version of its alias. */
    public KeyMaterialId rotate(KeyMaterialId expected, KeyPair material) throws IOException,
            GeneralSecurityException {
        return write(change -> change.rotate(expected, material));
    }

    public KeyMaterialId rotate(KeyMaterialId expected, SecretKey material)
            throws IOException, GeneralSecurityException {
        return write(change -> change.rotate(expected, material));
    }

    public KeyMaterialId rotate(KeyMaterialId expected, X509Certificate material)
            throws IOException, GeneralSecurityException {
        return write(change -> change.rotate(expected, material));
    }

    /** Deletes one version; other versions of the alias stay usable. */
    public void delete(KeyMaterialId id) throws IOException, GeneralSecurityException {
        write(change -> {
            change.delete(id);
            return null;
        });
    }

    /** Deletes every live version of the alias. */
    public void delete(String alias) throws IOException, GeneralSecurityException {
        write(change -> {
            change.delete(alias);
            return null;
        });
    }

    /** Reads one version as it is stored in the given revision. */
    public KeyMaterialEntry read(VcRevision.ReadTarget revision, KeyMaterialId id)
            throws IOException, GeneralSecurityException {
        requireAvailable();
        return repository.read(revision, id);
    }

    /** Applies one change to the accepted store and saves it; nothing is saved when it adds nothing. */
    <T> T write(CheckedFunction<KeyMaterialChange, T, GeneralSecurityException> action)
            throws IOException, GeneralSecurityException {
        requireAvailable();
        KeyMaterialChange change = repository.change();
        T result = action.apply(change);
        if (!change.isEmpty()) change.commit();
        return result;
    }

    public KeyMaterialId resolve(KeyMaterialId reference) {
        if (reference.version() != 0) return reference;
        requireAvailable();
        try {
            return new KeyMaterialId(reference.alias(), repository.latestVersion(reference.alias()));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("Cannot resolve material alias: " + reference.alias(), error);
        }
    }

    public boolean contains(KeyMaterialId descriptor) throws GeneralSecurityException {
        Objects.requireNonNull(descriptor, "descriptor");
        requireAvailable();
        return repository.contains(descriptor);
    }

    public boolean contains(String alias, Set<KeyMaterialPurpose> requiredPurposes) throws GeneralSecurityException {
        requireAvailable();
        Objects.requireNonNull(alias, "alias");
        return repository.containsAlias(alias, requiredPurposes);
    }

    public KeyMaterialEntry read(KeyMaterialId id) throws GeneralSecurityException {
        requireAvailable();
        return repository.read(id);
    }

    public byte[] sign(KeyMaterialId descriptor, byte[] payload) throws GeneralSecurityException {
        requireAvailable();
        KeyMaterialEntry entry = requireSigningMaterial(descriptor);
        requireBytes(payload, "Payload");
        Signature signer = Signature.getInstance(entry.algorithm().requireSignatureAlgorithm());
        signer.initSign(entry.keyPair().getPrivate());
        signer.update(payload);
        return signer.sign();
    }

    public boolean verify(KeyMaterialId descriptor, byte[] payload, byte[] signature)
            throws GeneralSecurityException {
        requireAvailable();
        KeyMaterialEntry entry = requireSigningMaterial(descriptor);
        requireBytes(payload, "Payload");
        requireBytes(signature, "Signature");
        Signature verifier = Signature.getInstance(entry.algorithm().requireSignatureAlgorithm());
        verifier.initVerify(entry.keyPair().getPublic());
        verifier.update(payload);
        return verifier.verify(signature);
    }

    private KeyMaterialEntry requireSigningMaterial(KeyMaterialId id) throws GeneralSecurityException {
        KeyMaterialEntry entry = read(id);
        if (entry.purposes().contains(KeyMaterialPurpose.TRUST_ANCHOR)
                || (!entry.purposes().contains(KeyMaterialPurpose.SERVER_SIGNING)
                        && !entry.purposes().contains(KeyMaterialPurpose.CERTIFICATE_AUTHORITY))) {
            throw new IllegalArgumentException("Signatures require server signing or CA material");
        }
        return entry;
    }

    public ConfigurationSecretEnvelope seal(KeyMaterialId descriptor, byte[] plaintext,
            ConfigurationSecretContext context) throws GeneralSecurityException {
        requireAvailable();
        if (plaintext == null || plaintext.length == 0 || context == null) {
            throw new IllegalArgumentException("Configuration secret and context must not be empty");
        }
        prepareConfigurationCipher(descriptor);
        return ConfigurationSecretCipher.seal(descriptor, requireCipher(descriptor), plaintext, context);
    }

    public byte[] open(KeyMaterialId descriptor, ConfigurationSecretEnvelope envelope,
            ConfigurationSecretContext context) throws GeneralSecurityException {
        requireAvailable();
        return ConfigurationSecretCipher.open(descriptor, requireCipher(descriptor), envelope, context);
    }

    private SecretKey requireCipher(KeyMaterialId id) throws GeneralSecurityException {
        KeyMaterialEntry entry = read(id);
        if (!entry.purposes().contains(KeyMaterialPurpose.CONFIGURATION_CIPHER)) {
            throw new IllegalArgumentException("Encryption requires configuration cipher material");
        }
        return ((KeyStore.SecretKeyEntry) entry.content()).getSecretKey();
    }

    public KeyMaterialId saveTrustAnchor(KeyMaterialId id, X509Certificate certificate)
            throws IOException, GeneralSecurityException {
        return write(change -> change.trustAnchor(id, certificate));
    }

    public KeyMaterialId installCertificateChain(KeyMaterialId id, KeySpec.Chain chain)
            throws IOException, GeneralSecurityException {
        return write(change -> change.installCertificateChain(id, chain.certificates(), chain.issuer()));
    }

    public KeyMaterialId rotate(KeyMaterialId expected, KeyPair pair, KeySpec.Chain chain)
            throws IOException, GeneralSecurityException {
        return write(change -> change.rotateCertificateChain(
                expected, pair, chain.certificates(), chain.issuer()));
    }

    public SSLContext createTlsContext(KeyMaterialId id, Optional<KeyMaterialId> issuer,
            List<KeyMaterialId> clientTrustAnchors) throws GeneralSecurityException {
        requireAvailable();
        KeyMaterialEntry identity = read(id);
        requirePurpose(identity, KeyMaterialPurpose.TLS_IDENTITY);
        Optional<X509Certificate> root = Optional.empty();
        if (issuer.isPresent()) root = Optional.of(trustAnchor(issuer.orElseThrow()));
        List<X509Certificate> chain = identity.certificateChain();
        if (StorageCertificate.matches(chain)) {
            throw new GeneralSecurityException("TLS identity must contain an issued certificate chain");
        }
        KeySpec.Chain.validateCertificateChain(chain, identity.publicKey(), root);
        char[] password = UUID.randomUUID().toString().toCharArray();
        try {
            KeyStore keyStore = KeyStore.getInstance(KeyMaterialConstants.DEFAULT_KEY_STORE_TYPE);
            keyStore.load(null, password);
            keyStore.setKeyEntry(id.alias(), identity.keyPair().getPrivate(), password,
                    chain.toArray(Certificate[]::new));
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(keyStore, password);
            KeyStore trustStore = KeyStore.getInstance(KeyMaterialConstants.DEFAULT_KEY_STORE_TYPE);
            trustStore.load(null, password);
            for (KeyMaterialId trustedCertificate : clientTrustAnchors) {
                trustStore.setCertificateEntry(
                        trustedCertificate.alias() + "@" + trustedCertificate.version(),
                        trustAnchor(trustedCertificate));
            }
            TrustManagerFactory trustFactory = TrustManagerFactory.getInstance(
                    TrustManagerFactory.getDefaultAlgorithm());
            trustFactory.init(trustStore);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(factory.getKeyManagers(), trustFactory.getTrustManagers(), null);
            return context;
        } catch (IOException e) {
            throw new GeneralSecurityException("Cannot create TLS key store", e);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    private X509Certificate trustAnchor(KeyMaterialId id) throws GeneralSecurityException {
        KeyMaterialEntry entry = read(id);
        requirePurpose(entry, KeyMaterialPurpose.TRUST_ANCHOR);
        return entry.trustedCertificate();
    }

    private static void requirePurpose(KeyMaterialEntry entry, KeyMaterialPurpose purpose)
            throws GeneralSecurityException {
        if (!entry.purposes().contains(purpose)) {
            throw new GeneralSecurityException("Key material purpose does not match: " + entry.id());
        }
    }

    private void prepareConfigurationCipher(KeyMaterialId id) throws GeneralSecurityException {
        if (repository.containsAlias(id.alias(), Set.of())) return;
        if (id.version() != 1) throw new GeneralSecurityException("Key material version not found: " + id);
        try {
            addCipherIfAbsent(id.alias());
        } catch (IOException | GeneralSecurityException | RuntimeException failure) {
            repository.close();
            throw new GeneralSecurityException("Cannot persist configuration cipher", failure);
        }
    }

    private void addCipherIfAbsent(String alias) throws IOException, GeneralSecurityException {
        try {
            write(change -> change.contains(alias) ? null : change.generate(alias,
                    KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER), KeyMaterialAlgorithm.AES,
                            256)));
        } catch (BlobStorageConflictException conflict) {
            if (repository.find(alias).isEmpty()) throw conflict;
        }
    }

    public synchronized void prepareSshHostKeys(List<String> aliases)
            throws IOException, GeneralSecurityException {
        if (!sshHostKeyPairs(aliases).isEmpty()) return;
        Set<KeyMaterialPurpose> ssh = Set.of(KeyMaterialPurpose.SSH_HOST);
        prepare(List.of(
                new KeyRequest(new KeyMaterialId("ssh-host-rsa-v1", 1),
                        KeySpec.of(ssh, KeyMaterialAlgorithm.RSA, KeyMaterialConstants.RSA_KEY_SIZE_BITS)),
                new KeyRequest(new KeyMaterialId("ssh-host-ec-v1", 1),
                        KeySpec.of(ssh, KeyMaterialAlgorithm.EC, KeyMaterialConstants.EC_KEY_SIZE_BITS))));
    }

    public List<KeyPair> sshHostKeyPairs(List<String> references) throws GeneralSecurityException {
        requireAvailable();
        if (references == null) throw new IllegalArgumentException("SSH host key references must not be null");
        Map<KeyMaterialId, KeyMaterialEntry> available = new java.util.LinkedHashMap<>();
        for (KeyMaterialEntry entry : repository.describeAll()) {
            if (entry.content() instanceof KeyStore.PrivateKeyEntry
                    && entry.purposes().contains(KeyMaterialPurpose.SSH_HOST)) {
                available.put(entry.id(), entry);
            }
        }
        List<KeyMaterialId> ids = List.copyOf(available.keySet());
        List<KeyMaterialId> selected = references.isEmpty() ? ids : selectSshHostKeys(ids, references);
        List<KeyPair> keys = new ArrayList<>();
        for (KeyMaterialId descriptor : selected) keys.add(available.get(descriptor).keyPair());
        return List.copyOf(keys);
    }

    public static KeyPair readRsaPrivateKey(char[] input) {
        try {
            if (input.length > 16384) throw new IllegalArgumentException();
            int start = 0;
            while (start < input.length && Character.isWhitespace(input[start])) start++;
            PrivateKey key = start < input.length && input[start] == '{'
                    ? readRsaJwk(input) : readRsaPem(input);
            if (!(key instanceof RSAPrivateCrtKey rsa)
                    || rsa.getModulus().bitLength() < 2048 || rsa.getModulus().bitLength() > 8192) {
                throw new IllegalArgumentException();
            }
            return new KeyPair(KeyFactory.getInstance("RSA").generatePublic(
                    new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent())), rsa);
        } catch (IOException | GeneralSecurityException | IllegalArgumentException | IllegalStateException invalid) {
            throw new IllegalArgumentException("Invalid RSA private key");
        }
    }

    private static PrivateKey readRsaPem(char[] pem) throws IOException {
        try (PEMParser parser = new PEMParser(new CharArrayReader(pem))) {
            Object parsed = parser.readObject();
            PrivateKeyInfo info = switch (parsed) {
                case PEMKeyPair pair -> pair.getPrivateKeyInfo();
                case PrivateKeyInfo privateKey -> privateKey;
                case null, default -> throw new IllegalArgumentException("Expected an unencrypted RSA private key");
            };
            if (parser.readObject() != null) throw new IllegalArgumentException("Expected exactly one private key");
            return new JcaPEMKeyConverter().getPrivateKey(info);
        }
    }

    private static PrivateKey readRsaJwk(char[] input) throws IOException, GeneralSecurityException {
        Map<String, BigInteger> values = new HashMap<>();
        HashSet<String> names = new HashSet<>();
        List<String> parameters = List.of("n", "e", "d", "p", "q", "dp", "dq", "qi");
        try (JsonReader reader = new JsonReader(new CharArrayReader(input))) {
            reader.setLenient(false);
            reader.beginObject();
            while (reader.hasNext()) {
                String name = reader.nextName();
                if (!names.add(name) || name.equals("oth")) throw new IllegalArgumentException();
                if (name.equals("kty")) {
                    if (reader.peek() != JsonToken.STRING || !reader.nextString().equals("RSA")) {
                        throw new IllegalArgumentException();
                    }
                } else if (parameters.contains(name)) {
                    if (reader.peek() != JsonToken.STRING) throw new IllegalArgumentException();
                    String encoded = reader.nextString();
                    if (encoded.length() > 1366 || !encoded.matches("[A-Za-z0-9_-]+")) {
                        throw new IllegalArgumentException();
                    }
                    byte[] bytes = Base64.getUrlDecoder().decode(encoded);
                    try {
                        if (bytes.length == 0 || bytes[0] == 0
                                || !Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).equals(encoded)) {
                            throw new IllegalArgumentException();
                        }
                        values.put(name, new BigInteger(1, bytes));
                    } finally {
                        Arrays.fill(bytes, (byte) 0);
                    }
                } else {
                    reader.skipValue();
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || !names.contains("kty") || values.size() != 8) {
                throw new IllegalArgumentException();
            }
        }
        BigInteger n = values.get("n");
        BigInteger e = values.get("e");
        BigInteger d = values.get("d");
        BigInteger p = values.get("p");
        BigInteger q = values.get("q");
        if (n.bitLength() < 2048 || n.bitLength() > 8192 || e.compareTo(BigInteger.ONE) <= 0
                || e.compareTo(n) >= 0 || d.compareTo(n) >= 0 || p.equals(q)
                || !p.multiply(q).equals(n) || !p.isProbablePrime(80) || !q.isProbablePrime(80)) {
            throw new IllegalArgumentException();
        }
        BigInteger pMinusOne = p.subtract(BigInteger.ONE);
        BigInteger qMinusOne = q.subtract(BigInteger.ONE);
        BigInteger lambda = pMinusOne.divide(pMinusOne.gcd(qMinusOne)).multiply(qMinusOne);
        if (!e.multiply(d).mod(lambda).equals(BigInteger.ONE)
                || !d.mod(pMinusOne).equals(values.get("dp")) || !d.mod(qMinusOne).equals(values.get("dq"))
                || !q.modInverse(p).equals(values.get("qi"))) {
            throw new IllegalArgumentException();
        }
        return KeyFactory.getInstance("RSA").generatePrivate(new RSAPrivateCrtKeySpec(
                n, e, d, p, q, values.get("dp"), values.get("dq"), values.get("qi")));
    }

    public void require(KeyMaterialId id, Set<KeyMaterialPurpose> purposes, KeyMaterialAlgorithm algorithm)
            throws GeneralSecurityException {
        if (repository == null) throw new GeneralSecurityException("Configuration material is unavailable");
        Objects.requireNonNull(id, "id");
        repository.validateExisting(id, purposes, algorithm);
    }

    public List<KeyMaterialId> inventory()
            throws GeneralSecurityException {
        if (repository == null) throw new GeneralSecurityException("Configuration material inventory is unavailable");
        return repository.inventory();
    }

    public KeyMaterialId configurationCipherKey() {
        return new KeyMaterialId("configuration-v1", 1);
    }

    private List<KeyMaterialId> selectSshHostKeys(List<KeyMaterialId> available,
            List<String> references) throws GeneralSecurityException {
        List<KeyMaterialId> selected = new ArrayList<>();
        for (String reference : references) {
            if (reference == null || reference.isBlank()) {
                throw new IllegalArgumentException("SSH host key alias must not be empty");
            }
            KeyMaterialId match = findExactSshHostKey(available, reference);
            if (match == null) {
                throw new GeneralSecurityException("SSH host key reference not found: " + reference);
            }
            if (selected.contains(match)) {
                throw new IllegalArgumentException("Duplicate SSH host key reference: " + reference);
            }
            selected.add(match);
        }
        return List.copyOf(selected);
    }

    private KeyMaterialId findExactSshHostKey(List<KeyMaterialId> available, String alias) {
        for (KeyMaterialId candidate : available) {
            if (alias.equals(candidate.alias())) return candidate;
        }
        return null;
    }

    @Override
    public synchronized void close() {
        if (repository != null) repository.close();
    }

    private void requireAvailable() {
        if (repository == null) throw new IllegalStateException("Key material is not available");
    }

    private static void requireBytes(byte[] value, String label) {
        if (value == null || value.length == 0) {
            throw new IllegalArgumentException(label + " must not be empty");
        }
    }
}
