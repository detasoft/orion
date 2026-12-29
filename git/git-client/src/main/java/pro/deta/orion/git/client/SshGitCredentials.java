package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;

import java.net.URI;
import java.security.KeyPair;
import java.util.Objects;
import java.util.Set;

public final class SshGitCredentials extends GitCredentials {
    private final Set<String> hosts;
    private final Source<KeyPair> key;

    private SshGitCredentials(GitCredentialKind kind, Source<char[]> secret, Source<KeyPair> key,
            Set<String> knownHosts) {
        super(kind, "", secret);
        this.key = key;
        hosts = GitProxyBinding.canonicalKnownHosts(knownHosts);
    }

    public static SshGitCredentials password(char[] password, Set<String> knownHosts) {
        return password(new Owned(password, true), knownHosts);
    }

    public static SshGitCredentials password(Source<char[]> password, Set<String> knownHosts) {
        return new SshGitCredentials(GitCredentialKind.PASSWORD, Objects.requireNonNull(password), null, knownHosts);
    }

    public static SshGitCredentials privateKey(char[] pem, Set<String> knownHosts) {
        return privateKey(new Owned(pem, false), knownHosts);
    }

    public static SshGitCredentials privateKey(Source<char[]> pem, Set<String> knownHosts) {
        return new SshGitCredentials(GitCredentialKind.PRIVATE_KEY, Objects.requireNonNull(pem), null, knownHosts);
    }

    public static SshGitCredentials keyPair(Source<KeyPair> key, Set<String> knownHosts) {
        return new SshGitCredentials(GitCredentialKind.PRIVATE_KEY, null, Objects.requireNonNull(key), knownHosts);
    }

    @Override
    public Set<String> knownHosts() { return hosts; }

    @Override
    void checkAddress(URI uri) throws GitClientTransportException {
        GitSshClientTransport.validate(uri);
    }

    KeyPair keyPair() throws GitClientTransportException {
        requireOpen();
        return key == null ? null : resolve(key);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof SshGitCredentials that && super.equals(that)
                && Objects.equals(key, that.key) && hosts.equals(that.hosts);
    }

    @Override
    public int hashCode() { return Objects.hash(super.hashCode(), key, hosts); }
}
