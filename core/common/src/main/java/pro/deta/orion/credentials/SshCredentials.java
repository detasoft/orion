package pro.deta.orion.credentials;

import org.apache.sshd.client.session.ClientSession;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import pro.deta.orion.keymaterial.KeyMaterialEntry;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;

import java.io.CharArrayReader;
import java.io.IOException;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

public final class SshCredentials extends Credentials {
    private final Set<String> hosts;
    private final Source<KeyPair> key;
    private final boolean password;

    private SshCredentials(Source<char[]> secret, Source<KeyPair> key, boolean password, Set<String> hosts) {
        super(secret);
        this.key = key;
        this.password = password;
        this.hosts = Set.copyOf(hosts);
    }

    public static SshCredentials password(char[] password, Set<String> knownHosts) {
        return password(new Owned(password, true), knownHosts);
    }

    public static SshCredentials password(Source<char[]> password, Set<String> knownHosts) {
        return new SshCredentials(Objects.requireNonNull(password), null, true, knownHosts);
    }

    public static SshCredentials privateKey(char[] pem, Set<String> knownHosts) {
        return privateKey(new Owned(pem, false), knownHosts);
    }

    public static SshCredentials privateKey(Source<char[]> pem, Set<String> knownHosts) {
        return new SshCredentials(Objects.requireNonNull(pem), null, false, knownHosts);
    }

    public SshCredentials(KeyPair keyPair) {
        this(null, borrowed(keyPair), false, Set.of());
    }

    private static Source<KeyPair> borrowed(KeyPair key) {
        if (key == null || key.getPrivate() == null || key.getPublic() == null) {
            throw new IllegalArgumentException("SSH credentials must include a public and private key");
        }
        return () -> new KeyPair(key.getPublic(), key.getPrivate());
    }

    public static SshCredentials keyPair(KeyPair key, Set<String> knownHosts) {
        return new SshCredentials(null, borrowed(key), false, knownHosts);
    }

    public static SshCredentials kms(OrionKeyMaterial material, KeyMaterialId key, Set<String> knownHosts) {
        return new SshCredentials(null, new NamedKey(Objects.requireNonNull(material), Objects.requireNonNull(key)),
                false, knownHosts);
    }

    public Set<String> knownHosts() { return hosts; }
    public boolean usesPassword() { return password; }

    @Override
    public boolean supports(URI uri) {
        return "ssh".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
    }

    public void configure(ClientSession session) throws IOException {
        if (!password) {
            session.addPublicKeyIdentity(keyPair());
            return;
        }
        char[] value = copyCharacters(true);
        try {
            session.addPasswordIdentity(new String(value));
        } finally {
            Arrays.fill(value, '\0');
        }
    }

    KeyPair keyPair() throws IOException {
        requireOpen();
        if (password) throw new IllegalStateException("Expected SSH key");
        if (key != null) return resolve(key);
        char[] value = copyCharacters(false);
        try {
            return parseKeyPair(value);
        } finally {
            Arrays.fill(value, '\0');
        }
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SshCredentials that && super.equals(that) && password == that.password
                && Objects.equals(key, that.key) && hosts.equals(that.hosts);
    }

    @Override
    public int hashCode() { return Objects.hash(super.hashCode(), key, password, hosts); }

    private record NamedKey(OrionKeyMaterial material, KeyMaterialId key) implements Source<KeyPair> {
        @Override
        public KeyPair get() throws GeneralSecurityException {
            KeyMaterialEntry entry = material.read(material.resolve(key));
            if (!entry.purposes().contains(KeyMaterialPurpose.SSH_CLIENT)) {
                throw new GeneralSecurityException("Key is not authorized for SSH_CLIENT: " + entry.id());
            }
            return entry.keyPair();
        }
    }

    private static KeyPair parseKeyPair(char[] secret) throws IOException {
        try (PEMParser parser = new PEMParser(new CharArrayReader(secret))) {
            Object parsed = parser.readObject();
            JcaPEMKeyConverter converter = new JcaPEMKeyConverter();
            if (parsed instanceof PEMKeyPair keyPair) {
                return converter.getKeyPair(keyPair);
            }
            if (parsed instanceof PrivateKeyInfo keyInfo) {
                PrivateKey privateKey = converter.getPrivateKey(keyInfo);
                if (privateKey instanceof RSAPrivateCrtKey rsa) {
                    RSAPublicKeySpec publicSpec = new RSAPublicKeySpec(
                            rsa.getModulus(), rsa.getPublicExponent());
                    return new KeyPair(KeyFactory.getInstance("RSA").generatePublic(publicSpec), privateKey);
                }
            }
        } catch (Exception error) {
            throw new IOException("Invalid SSH private key");
        }
        throw new IOException("Unsupported SSH private key");
    }
}
