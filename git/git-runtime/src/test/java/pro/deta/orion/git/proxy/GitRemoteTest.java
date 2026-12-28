package pro.deta.orion.git.proxy;

import org.junit.jupiter.api.Test;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.git.client.GitCredentials;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;

import java.net.URI;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitRemoteTest {
    private final BootstrapSecretResolver secrets = new BootstrapSecretResolver(Map.of(
            "ORION_GIT_CREDENTIAL", "test-token", "HTTP_PASSWORD", "http-test",
            "SSH_PASSWORD", "ssh-test", "SSH_KEY", "key-test"));

    private GitAuthorizer authorizer(BootstrapSourceConfig config) {
        return GitAuthorizerFactory.bootstrap(GitRemote.parse(config), config, secrets);
    }

    @Test
    void explicitAuthorizationTypeMustMatchTheTransport() {
        String https = "git+https://example.test/repo.git";
        assertThat(authorizer(config(https, auth("token", "env:TOKEN", "type", "https"))))
                .isEqualTo(authorizer(config(https, auth("token", "env:TOKEN"))))
                .isNotEqualTo(authorizer(config(https, auth("token", "env:OTHER"))));
        assertThat(authorizer(config("git+ssh://git@example.test/repo.git",
                auth("private-key", "env:KEY", "type", "ssh")))).isNotNull();
        assertThatThrownBy(() -> authorizer(config(https, auth("token", "env:TOKEN", "type", "ssh"))))
                .hasMessage("Remote Git auth type does not match transport");
    }

    @Test
    void rejectsHostKeysForGitHubApps() {
        BootstrapSourceConfig app = config("git+https://github.com/team/repo.git",
                Map.of("type", "github-app", "appId", "1", "installationId", "2",
                        "privateKey", "env:KEY", "knownHosts", "ssh-ed25519 AQ=="));
        assertThatThrownBy(() -> authorizer(app)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("GitHub App requires only");
    }

    @Test
    void parsesProxyWithAnEncodedPathAndSelectedBranch() {
        GitRemote remote = GitRemote.proxy(URI.create("proxy://git+https://example.test/a%2Fb.git?branch=dev"));
        assertThat(remote.remoteUri()).isEqualTo(URI.create("https://example.test/a%2Fb.git"));
        assertThat(remote.refName()).isEqualTo("refs/heads/dev");
        assertThatThrownBy(() -> GitRemote.proxy(URI.create("proxy://git+file:///repo.git#fragment")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesRemoteWithoutPuttingSecretsInTheUri() throws Exception {
        BootstrapSourceConfig config = config(
                "git+https://example.test/team/orion.git?ref=configuration",
                Map.of(
                        "credentialKind", "token",
                        "credential", "env:ORION_GIT_CREDENTIAL"));

        GitRemote location = GitRemote.parse(config);

        assertThat(location.remoteUri()).isEqualTo(
                URI.create("https://example.test/team/orion.git"));
        assertThat(location.refName()).isEqualTo("refs/heads/configuration");
        try (GitCredentials credentials = authorizer(config).authorize()) {
            assertThat(credentials.kind()).isEqualTo(GitCredentialKind.TOKEN);
            assertThat(credentials.copyCharacters()).containsExactly("test-token".toCharArray());
        }
    }

    @Test
    void preservesEncodedRepositoryPathWhenBuildingTransportUri() {
        GitRemote location = GitRemote.parse(config(
                "git+file:///srv/git/team%20config.git?ref=main",
                fileAuth()));

        assertThat(location.remoteUri()).isEqualTo(
                URI.create("file:///srv/git/team%20config.git"));
    }

    @Test
    void acceptsFileTransportWithoutCredential() throws Exception {
        BootstrapSourceConfig file = config("git+file:///srv/git/config.git", fileAuth());
        GitAuthorizer first = authorizer(file);
        assertThat(authorizer(file)).isEqualTo(first);
        try (GitCredentials credentials = first.authorize()) {
            assertThat(credentials.kind()).isEqualTo(GitCredentialKind.NONE);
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

        assertThat(GitRemote.parse(configuration).proxyName())
                .isEqualTo(GitRemote.parse(material).proxyName());
    }

    @Test
    void canonicalizesEquivalentNetworkAndFileUpstreams() {
        GitRemote networkAlias = GitRemote.parse(config(
                "git+HTTPS://Example.TEST:443/team/./orion.git",
                validAuth()));
        GitRemote equivalentNetworkAlias = GitRemote.parse(config(
                "git+https://example.test/team/orion.git",
                validAuth()));
        GitRemote fileAlias = GitRemote.parse(config(
                "git+file:///srv/git/team/../orion.git",
                fileAuth()));
        GitRemote equivalentFileAlias = GitRemote.parse(config(
                "git+file:///srv/git/orion.git",
                fileAuth()));

        assertThat(networkAlias.proxyName()).isEqualTo(equivalentNetworkAlias.proxyName());
        assertThat(fileAlias.proxyName()).isEqualTo(equivalentFileAlias.proxyName());
    }

    @Test
    void canonicalIdentityPreservesEncodedPathUsernameAndNonDefaultPort() {
        GitRemote encoded = GitRemote.parse(config(
                "git+https://example.test/team%2Frepo.git",
                validAuth()));
        GitRemote slash = GitRemote.parse(config(
                "git+https://example.test/team/repo.git",
                validAuth()));
        GitRemote sshUser = GitRemote.parse(config(
                "git+ssh://git@example.test/repo.git",
                auth("password", "env:SSH_PASSWORD")));
        GitRemote anotherSshUser = GitRemote.parse(config(
                "git+ssh://deploy@example.test/repo.git",
                auth("password", "env:SSH_PASSWORD")));
        GitRemote nonDefaultPort = GitRemote.parse(config(
                "git+https://example.test:8443/repo.git",
                validAuth()));
        GitRemote defaultPort = GitRemote.parse(config(
                "git+https://example.test/repo.git",
                validAuth()));

        assertThat(encoded.proxyName()).isNotEqualTo(slash.proxyName());
        assertThat(sshUser.proxyName()).isNotEqualTo(anotherSshUser.proxyName());
        assertThat(nonDefaultPort.proxyName()).isNotEqualTo(defaultPort.proxyName());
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

        assertThat(GitRemote.parse(main).proxyName())
                .isNotEqualTo(GitRemote.parse(anotherRef).proxyName());
        assertThat(GitRemote.parse(main).proxyName())
                .isNotEqualTo(GitRemote.parse(anotherUpstream).proxyName());
    }

    @Test
    void parsesSupportedNetworkCredentialKinds() throws Exception {
        String ssh = "git+ssh://git@example.test/repo.git";
        GitAuthorizer basic = authorizer(config("git+http://example.test/repo.git",
                auth("password", "env:HTTP_PASSWORD", "credentialUsername", "orion")));
        try (GitCredentials http = basic.authorize();
             GitCredentials password = authorizer(config(ssh, auth("password", "env:SSH_PASSWORD"))).authorize();
             GitCredentials key = authorizer(config(ssh, auth("private-key", "env:SSH_KEY"))).authorize()) {
            assertThat(http.username()).isEqualTo("orion");
            assertThat(password.kind()).isEqualTo(GitCredentialKind.PASSWORD);
            assertThat(key.kind()).isEqualTo(GitCredentialKind.PRIVATE_KEY);
        }
    }

    @Test
    void rejectsCredentialKindsThatDoNotMatchTransport() {
        assertThatThrownBy(() -> authorizer(config(
                "git+https://example.test/repo.git",
                auth("private-key", "env:SSH_KEY"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential kind does not match transport");
        assertThatThrownBy(() -> authorizer(config(
                "git+ssh://git@example.test/repo.git",
                auth("token", "env:HTTP_TOKEN"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential kind does not match transport");
        assertThatThrownBy(() -> authorizer(config(
                "git+file:///srv/git/config.git",
                auth("token", "env:HTTP_TOKEN"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git credential kind does not match transport");
    }

    @Test
    void rejectsSymbolicOrUnsafeSelectedRefs() {
        assertThatThrownBy(() -> authorizer(config(
                "git+file:///srv/git/config.git?ref=HEAD",
                fileAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap ref must be a full Git ref name");
        assertThatThrownBy(() -> authorizer(config(
                "git+file:///srv/git/config.git?ref=refs/heads/../secret",
                fileAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap ref must be a full Git ref name");
    }

    @Test
    void rejectsSecretBearingOrUnsafeLocations() {
        assertThatThrownBy(() -> authorizer(config(
                "git+https://user:plain@example.test/repo.git",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI must not contain credentials");
        assertThatThrownBy(() -> authorizer(config(
                "git+https://plain-token@example.test/repo.git",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI must not contain credentials");
        assertThatThrownBy(() -> authorizer(config(
                "git+ssh://user:encoded%3Asecret@example.test/repo.git",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI must not contain credentials")
                .hasMessageNotContaining("secret");
        assertThatThrownBy(() -> authorizer(config(
                "git+https://example.test/repo.git?credential=plain",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI contains unsupported parameters");
        assertThatThrownBy(() -> authorizer(config(
                "git+https://example.test/repo.git?credential=plain secret",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid remote Git bootstrap URI")
                .hasMessageNotContaining("plain secret");
        assertThatThrownBy(() -> authorizer(config(
                "git+https://example.test/repo.git#credential",
                validAuth())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Remote Git bootstrap URI must not contain a fragment");
        assertThatThrownBy(() -> authorizer(config(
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
