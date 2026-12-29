package pro.deta.orion.git.client;

import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.Objects;

/**
 * Credentials shared by Git transports. The owner closes this object after the operation or connection;
 * transports clear temporary character copies and borrow key pairs from their owner.
 * URI schemes select transports. The credential kind determines how the transport interprets the secret.
 */
public sealed class GitCredentials implements AutoCloseable permits GitHubGitCredentials {
    private final GitCredentialKind kind;
    private final String username;
    private final char[] characters;
    private KeyPair keyPair;
    private boolean closed;

    public GitCredentials(GitCredentialKind kind, String username, char[] characters) {
        this.kind = Objects.requireNonNull(kind, "kind");
        this.username = Objects.requireNonNull(username, "username");
        Objects.requireNonNull(characters, "characters");
        if ((kind == GitCredentialKind.NONE && characters.length != 0)
                || ((kind == GitCredentialKind.TOKEN || kind == GitCredentialKind.PRIVATE_KEY)
                && characters.length == 0)) {
            throw new IllegalArgumentException("Credential kind requires a matching secret");
        }
        this.characters = characters.clone();
    }

    private GitCredentials(KeyPair keyPair) {
        kind = GitCredentialKind.PRIVATE_KEY;
        username = "";
        characters = new char[0];
        this.keyPair = Objects.requireNonNull(keyPair, "keyPair");
    }

    public static GitCredentials sshKey(KeyPair keyPair) {
        return new GitCredentials(keyPair);
    }

    synchronized KeyPair keyPair() {
        requireOpen();
        return keyPair;
    }

    public static GitCredentials none() {
        return new GitCredentials(GitCredentialKind.NONE, "", new char[0]);
    }

    public GitCredentialKind kind() {
        return kind;
    }

    public String username() {
        return username;
    }

    public synchronized char[] copyCharacters() {
        requireOpen();
        return characters.clone();
    }

    synchronized void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Git credentials are closed");
        }
    }

    void validateHttp(URI repositoryUri) throws GitClientTransportException {
        validateFor(repositoryUri, GitCredentialKind.NONE, GitCredentialKind.PASSWORD, GitCredentialKind.TOKEN);
        if (kind == GitCredentialKind.PASSWORD
                && (username.isBlank() || username.indexOf(':') >= 0
                || username.indexOf('\n') >= 0 || username.indexOf('\r') >= 0)) {
            throw new GitClientTransportException(GitClientFailure.Kind.AUTHENTICATION_FAILED, false,
                    "Invalid Basic authentication username");
        }
    }

    void validateFor(URI repositoryUri, GitCredentialKind... supported) throws GitClientTransportException {
        requireOpen();
        for (GitCredentialKind candidate : supported) {
            if (kind == candidate) {
                return;
            }
        }
        throw new GitClientTransportException(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED, false,
                "Credential kind is not supported by the selected Git transport");
    }

    @Override
    public synchronized void close() {
        Arrays.fill(characters, '\0');
        keyPair = null;
        closed = true;
    }
}
