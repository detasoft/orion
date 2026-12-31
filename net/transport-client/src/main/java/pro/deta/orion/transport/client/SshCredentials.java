package pro.deta.orion.transport.client;

import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.util.security.SecurityUtils;
import pro.deta.orion.keymaterial.KeyMaterialEntry;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;

/** SSH identity: a password, a PEM private key or a key pair source. Secrets are read on each connection. */
public abstract sealed class SshCredentials extends Credentials
        permits SshCredentials.Password, SshCredentials.Pem, SshCredentials.Key {
    private final Set<String> hosts;

    private SshCredentials(Source<char[]> secret, Set<String> knownHosts) {
        super(secret);
        hosts = Set.copyOf(knownHosts);
    }

    public static SshCredentials password(char[] password, Set<String> knownHosts) {
        return password(new Owned(password, true), knownHosts);
    }

    public static SshCredentials password(Source<char[]> password, Set<String> knownHosts) {
        return new Password(Objects.requireNonNull(password), knownHosts);
    }

    public static SshCredentials privateKey(char[] pem, Set<String> knownHosts) {
        return privateKey(new Owned(pem, false), knownHosts);
    }

    public static SshCredentials privateKey(Source<char[]> pem, Set<String> knownHosts) {
        return new Pem(Objects.requireNonNull(pem), knownHosts);
    }

    public static SshCredentials keyPair(KeyPair key, Set<String> knownHosts) {
        if (key == null || key.getPrivate() == null || key.getPublic() == null) {
            throw new IllegalArgumentException("SSH credentials must include a public and private key");
        }
        return new Key(() -> new KeyPair(key.getPublic(), key.getPrivate()), knownHosts);
    }

    public static SshCredentials kms(OrionKeyMaterial material, KeyMaterialId key, Set<String> knownHosts) {
        return new Key(new NamedKey(Objects.requireNonNull(material), Objects.requireNonNull(key)), knownHosts);
    }

    public final Set<String> knownHosts() { return hosts; }
    public final boolean usesPassword() { return this instanceof Password; }

    @Override
    public final boolean supports(URI uri) {
        return "ssh".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
    }

    /** Adds this identity to the session; the caller runs the authentication. */
    abstract void configure(ClientSession session) throws IOException;

    @Override
    public boolean equals(Object other) {
        return other instanceof SshCredentials that && super.equals(that) && hosts.equals(that.hosts);
    }

    @Override
    public int hashCode() { return Objects.hash(super.hashCode(), hosts); }

    static final class Password extends SshCredentials {
        private Password(Source<char[]> password, Set<String> knownHosts) {
            super(password, knownHosts);
        }

        @Override
        void configure(ClientSession session) throws IOException {
            char[] value = copyCharacters(true);
            try {
                session.addPasswordIdentity(new String(value));
            } finally {
                Arrays.fill(value, '\0');
            }
        }
    }

    static final class Pem extends SshCredentials {
        private Pem(Source<char[]> pem, Set<String> knownHosts) {
            super(pem, knownHosts);
        }

        @Override
        void configure(ClientSession session) throws IOException {
            char[] value = copyCharacters(false);
            try {
                session.addPublicKeyIdentity(parseKeyPair(value));
            } finally {
                Arrays.fill(value, '\0');
            }
        }
    }

    static final class Key extends SshCredentials {
        private final Source<KeyPair> key;

        private Key(Source<KeyPair> key, Set<String> knownHosts) {
            super(null, knownHosts);
            this.key = key;
        }

        @Override
        void configure(ClientSession session) throws IOException {
            session.addPublicKeyIdentity(keyPair());
        }

        KeyPair keyPair() throws IOException {
            requireOpen();
            return resolve(key);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Key that && super.equals(that) && key.equals(that.key);
        }

        @Override
        public int hashCode() { return Objects.hash(super.hashCode(), key); }
    }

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
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(secret));
        byte[] bytes = encoded.array();
        try (ByteArrayInputStream input = new ByteArrayInputStream(bytes, 0, encoded.limit())) {
            Iterator<KeyPair> keys = SecurityUtils.loadKeyPairIdentities(null, () -> "SSH private key", input, null)
                    .iterator();
            if (keys.hasNext()) return keys.next();
        } catch (IOException | GeneralSecurityException | RuntimeException error) {
            throw new IOException("Invalid SSH private key");
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
        throw new IOException("Unsupported SSH private key");
    }
}
