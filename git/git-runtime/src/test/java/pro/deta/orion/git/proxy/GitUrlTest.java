package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.HttpCredentials;
import pro.deta.orion.transport.client.SshCredentials;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static pro.deta.orion.git.proxy.GitRepositoryFactory.proxyName;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitUrlTest {
    private final BootstrapSecretResolver secrets = new BootstrapSecretResolver(Map.of(
            "ORION_GIT_CREDENTIAL", "test-token", "HTTP_PASSWORD", "http-test",
            "SSH_PASSWORD", "ssh-test", "SSH_KEY", "key-test"));

    private static GitUrl parse(BootstrapSourceConfig config) {
        return GitUrl.parse(GitUrl.parseUri(config.getLocation()), config.selectedRef());
    }

    private Credentials credentials(BootstrapSourceConfig config) {
        return RuntimeGitCredentials.bootstrap(parse(config), config, secrets);
    }

    @Test
    void explicitAuthorizationTypeMustMatchTheTransport() {
        String https = "git+https://example.test/repo.git";
        assertThat(credentials(config(https, auth("token", "env:TOKEN", "type", "https"))))
                .isEqualTo(credentials(config(https, auth("token", "env:TOKEN"))))
                .isNotEqualTo(credentials(config(https, auth("token", "env:OTHER"))));
        assertThat(credentials(config("git+ssh://git@example.test/repo.git",
                auth("private-key", "env:KEY", "type", "ssh")))).isNotNull();
        assertThatThrownBy(() -> credentials(config(https, auth("token", "env:TOKEN", "type", "ssh"))))
                .hasMessage("Remote Git auth type does not match transport");
    }

    @Test
    void rejectsHostKeysForGitHubApps() {
        BootstrapSourceConfig app = config("git+https://github.com/team/repo.git",
                Map.of("type", "github-app", "appId", "1", "installationId", "2",
                        "privateKey", "env:KEY", "knownHosts", "ssh-ed25519 AQ=="));
        assertThatThrownBy(() -> credentials(app)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("GitHub App requires only");
    }

    @ParameterizedTest
    @MethodSource("invalidAuth")
    void rejectsInvalidAuthWithItsOwnMessage(Map<String, String> auth, String message) {
        assertThatThrownBy(() -> credentials(config("git+https://example.test/repo.git", auth)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(message);
    }

    private static Stream<Arguments> invalidAuth() {
        return Stream.of(
                Arguments.of(auth("token", "env:T", "knownHosts", "ssh-ed25519 AQ=="),
                        "Remote Git trusted host keys require SSH"),
                Arguments.of(Map.of("credential", "env:T"), "Remote Git credential kind must be configured"),
                Arguments.of(auth("magic", "env:T"), "Unsupported remote Git credential kind"),
                Arguments.of(auth("password", "env:P"), "Remote Git basic credential username must be configured"),
                Arguments.of(auth("password", "env:P", "credentialUsername", "a:b"),
                        "Remote Git basic credential username is invalid"),
                Arguments.of(auth("token", "env:T", "credentialUsername", "orion"),
                        "Remote Git credential username does not match credential kind"),
                Arguments.of(Map.of("type", "github-app", "appId", "x", "installationId", "2", "privateKey", "env:K"),
                        "Invalid GitHub App identifiers"));
    }

    @Test
    void parsesProxyWithAnEncodedPathAndSelectedBranch() {
        GitUrl remote = GitUrl.proxy(URI.create("proxy://git+https://example.test/a%2Fb.git?branch=dev"));
        assertThat(remote.remoteUri()).isEqualTo(URI.create("https://example.test/a%2Fb.git"));
        assertThat(remote.refName()).isEqualTo("refs/heads/dev");
        assertThatThrownBy(() -> GitUrl.proxy(URI.create("proxy://git+file:///repo.git#fragment")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lastValueWinsAndBlankRefFallsBackToBranch() {
        URI source = URI.create("git+https://example.test/repo?ref=release&branch=dev%26ops&ref=");
        assertThat(GitUrl.parse(source, "main").refName()).isEqualTo("refs/heads/dev&ops");
    }

    @Test
    void fileUrlDoesNotDependOnDirectoryExistence(@TempDir Path root) throws Exception {
        Path directory = root.resolve("repo.git");
        URI source = URI.create("git+" + directory.toUri());
        GitUrl before = GitUrl.parse(source, "main");
        Files.createDirectory(directory);
        assertThat(GitUrl.parse(source, "main")).isEqualTo(before);
    }

    @Test
    void parsesRemoteWithoutPuttingSecretsInTheUri() throws Exception {
        BootstrapSourceConfig config = config(
                "git+https://example.test/team/orion.git?ref=configuration",
                Map.of(
                        "credentialKind", "token",
                        "credential", "env:ORION_GIT_CREDENTIAL"));

        GitUrl location = parse(config);

        assertThat(location.remoteUri()).isEqualTo(
                URI.create("https://example.test/team/orion.git"));
        assertThat(location.refName()).isEqualTo("refs/heads/configuration");
        try (Credentials credentials = credentials(config)) {
            assertThat(credentials).isInstanceOf(HttpCredentials.class);
            credentials.validate(location.remoteUri());
        }
    }

    @Test
    void preservesEncodedRepositoryPathWhenBuildingTransportUri() {
        GitUrl location = parse(config(
                "git+file:///srv/git/team%20config.git?ref=main",
                fileAuth()));

        assertThat(location.remoteUri()).isEqualTo(
                URI.create("file:///srv/git/team%20config.git"));
    }

    @Test
    void acceptsFileTransportWithoutCredential() throws Exception {
        BootstrapSourceConfig file = config("git+file:///srv/git/config.git", fileAuth());
        try (Credentials credentials = credentials(file)) {
            assertThat(credentials(file)).isEqualTo(credentials);
            assertThat(credentials).isInstanceOf(Credentials.Anonymous.class);
        }
    }

    @Test
    void usesTheSameProxyIdentityForDifferentPathsOnOneUpstreamRef() {
        BootstrapSourceConfig configuration = config(
                "git+file:///srv/git/config.git",
                fileAuth());
        BootstrapSourceConfig material = config(
                "git+file:///srv/git/config.git",
                fileAuth());
        configuration.setPath("orion.xml");
        material.setPath("security/material.p12");

        assertThat(proxyName(parse(configuration)))
                .isEqualTo(proxyName(parse(material)));
    }

    @Test
    void canonicalizesEquivalentNetworkAndFileUpstreams() {
        GitUrl networkAlias = parse(config(
                "git+HTTPS://Example.TEST:443/team/./orion.git",
                validAuth()));
        GitUrl equivalentNetworkAlias = parse(config(
                "git+https://example.test/team/orion.git",
                validAuth()));
        GitUrl fileAlias = parse(config(
                "git+file:///srv/git/team/../orion.git",
                fileAuth()));
        GitUrl equivalentFileAlias = parse(config(
                "git+file:///srv/git/orion.git",
                fileAuth()));

        assertThat(proxyName(networkAlias)).isEqualTo(proxyName(equivalentNetworkAlias));
        assertThat(proxyName(fileAlias)).isEqualTo(proxyName(equivalentFileAlias));
    }

    @Test
    void canonicalIdentityPreservesEncodedPathUsernameAndNonDefaultPort() {
        GitUrl encoded = parse(config(
                "git+https://example.test/team%2Frepo.git",
                validAuth()));
        GitUrl slash = parse(config(
                "git+https://example.test/team/repo.git",
                validAuth()));
        GitUrl sshUser = parse(config(
                "git+ssh://git@example.test/repo.git",
                auth("password", "env:SSH_PASSWORD")));
        GitUrl anotherSshUser = parse(config(
                "git+ssh://deploy@example.test/repo.git",
                auth("password", "env:SSH_PASSWORD")));
        GitUrl nonDefaultPort = parse(config(
                "git+https://example.test:8443/repo.git",
                validAuth()));
        GitUrl defaultPort = parse(config(
                "git+https://example.test/repo.git",
                validAuth()));

        assertThat(proxyName(encoded)).isNotEqualTo(proxyName(slash));
        assertThat(proxyName(sshUser)).isNotEqualTo(proxyName(anotherSshUser));
        assertThat(proxyName(nonDefaultPort)).isNotEqualTo(proxyName(defaultPort));
    }

    @Test
    void differentUpstreamsOrRefsUseDifferentProxyIdentities() {
        BootstrapSourceConfig main = config(
                "git+https://example.test/orion.git",
                validAuth());
        BootstrapSourceConfig anotherRef = config(
                "git+https://example.test/orion.git",
                validAuth());
        anotherRef.setRef("refs/heads/configuration");
        BootstrapSourceConfig anotherUpstream = config(
                "git+https://mirror.example.test/orion.git",
                validAuth());

        assertThat(proxyName(parse(main)))
                .isNotEqualTo(proxyName(parse(anotherRef)));
        assertThat(proxyName(parse(main)))
                .isNotEqualTo(proxyName(parse(anotherUpstream)));
    }

    @Test
    void parsesSupportedNetworkCredentialKinds() throws Exception {
        String ssh = "git+ssh://git@example.test/repo.git";
        try (Credentials http = credentials(config("git+http://example.test/repo.git",
                     auth("password", "env:HTTP_PASSWORD", "credentialUsername", "orion")));
             Credentials password = credentials(config(ssh, auth("password", "env:SSH_PASSWORD")));
             Credentials key = credentials(config(ssh, auth("private-key", "env:SSH_KEY")))) {
            assertThat(http).isInstanceOf(HttpCredentials.class);
            assertThat(((SshCredentials) password).usesPassword()).isTrue();
            assertThat(((SshCredentials) key).usesPassword()).isFalse();
        }
    }

    @Test
    void rejectsCredentialKindsThatDoNotMatchTransport() {
        assertThatThrownBy(() -> credentials(config(
                "git+https://example.test/repo.git",
                auth("private-key", "env:SSH_KEY"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential kind does not match transport");
        assertThatThrownBy(() -> credentials(config(
                "git+ssh://git@example.test/repo.git",
                auth("token", "env:HTTP_TOKEN"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential kind does not match transport");
        assertThatThrownBy(() -> credentials(config(
                "git+file:///srv/git/config.git",
                auth("token", "env:HTTP_TOKEN"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential kind does not match transport");
    }

    @Test
    void rejectsSymbolicOrUnsafeSelectedRefs() {
        assertThatThrownBy(() -> credentials(config(
                "git+file:///srv/git/config.git?ref=HEAD",
                fileAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid proxy ref");
        assertThatThrownBy(() -> credentials(config(
                "git+file:///srv/git/config.git?ref=refs/heads/../secret",
                fileAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid proxy ref");
    }

    @Test
    void rejectsSecretBearingOrUnsafeLocations() {
        assertThatThrownBy(() -> credentials(config(
                "git+https://user:plain@example.test/repo.git",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid proxy upstream URI");
        assertThatThrownBy(() -> credentials(config(
                "git+https://plain-token@example.test/repo.git",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid proxy upstream URI");
        assertThatThrownBy(() -> credentials(config(
                "git+ssh://user:encoded%3Asecret@example.test/repo.git",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid proxy upstream URI")
                .hasMessageNotContaining("secret");
        assertThatThrownBy(() -> credentials(config(
                "git+https://example.test/repo.git?credential=plain",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI contains unsupported parameters");
        assertThatThrownBy(() -> credentials(config(
                "git+https://example.test/repo.git?credential=plain secret",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid remote Git bootstrap URI")
                .hasMessageNotContaining("plain secret");
        assertThatThrownBy(() -> credentials(config(
                "git+https://example.test/repo.git#credential",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI must not contain a fragment");
        assertThatThrownBy(() -> credentials(config(
                "git+https://example.test/repo.git",
                Map.of(
                        "credentialKind", "token",
                        "credential", "plain-secret"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential must use env: or file:");
    }

    private static BootstrapSourceConfig config(
            String location,
            Map<String, String> auth) {
        BootstrapSourceConfig config = new BootstrapSourceConfig();
        config.setLocation(location);
        config.setRef("refs/heads/main");
        config.setPath("orion.xml");
        config.setAuth(auth);
        return config;
    }

    private static Map<String, String> validAuth() {
        return auth("token", "env:GIT_TOKEN");
    }

    private static Map<String, String> fileAuth() {
        return Map.of();
    }

    private static Map<String, String> auth(String kind, String credential, String... extra) {
        java.util.LinkedHashMap<String, String> auth = new java.util.LinkedHashMap<>();
        auth.put("credentialKind", kind);
        auth.put("credential", credential);
        for (int index = 0; index < extra.length; index += 2) {
            auth.put(extra[index], extra[index + 1]);
        }
        return Map.copyOf(auth);
    }
}
