package pro.deta.orion.git.proxy;

import pro.deta.orion.git.proxy.GitRepositoryFactory.BootstrapSource;

import pro.deta.orion.util.VcRevision;


import pro.deta.orion.keymaterial.KeyMaterialCodec;
import pro.deta.orion.keymaterial.KeyMaterialRepository;
import pro.deta.orion.keymaterial.KeySpec;

import pro.deta.orion.git.nativestorage.GitStorage;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.shell.UnknownCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.util.Result;
import pro.deta.orion.git.client.GitClientException;
import pro.deta.orion.git.client.GitClientFailure;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import java.util.Set;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BootstrapSshTrustTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static BootstrapSource bootstrapSource(String id) {
        return id.equals("configuration")
                ? BootstrapSource.CONFIGURATION : BootstrapSource.MATERIAL;
    }

    @ParameterizedTest
    @CsvSource({"configuration,", "material,''"})
    void requiresTrustedHostBeforeConnecting(String sourceId, String keys) throws Exception {
        try (Fixture fixture = new Fixture()) {
            assertThatThrownBy(() -> fixture.provider.bootstrap.initializeBootstrap(
                    bootstrapSource(sourceId), fixture.source(keys), fixture.provider.repositories))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("SSH requires a trusted host key");
            assertThat(fixture.authentications).hasValue(0);
        }
    }

    @Test
    void rejectsMismatchedKeyBeforeAuthentication() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String previous = PublicKeyEntry.toString(KeyPairGenerator.getInstance("EC")
                    .generateKeyPair().getPublic());
            assertThatThrownBy(() -> fixture.provider.bootstrap.initializeBootstrap(
                    BootstrapSource.CONFIGURATION, fixture.source(previous), fixture.provider.repositories))
                    .isInstanceOf(BootstrapGitProxyException.class);
            assertThat(fixture.authentications).hasValue(0);
        }
    }

    @Test
    void acceptsConfiguredKey() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.provider.bootstrap.initializeBootstrap(
                    BootstrapSource.CONFIGURATION, fixture.source(fixture.key()), fixture.provider.repositories);
            assertThat(fixture.authentications.get()).isPositive();
        }
    }

    @ParameterizedTest
    @CsvSource({"configuration", "material"})
    void rejectsChangedHostKeyAfterActivation(String sourceId) throws Exception {
        try (Fixture fixture = new Fixture(); OrionKeyMaterial material = material()) {
            var source = bootstrapSource(sourceId);
            fixture.provider.bootstrap.initializeBootstrap(
                    source, fixture.source(fixture.key()), fixture.provider.repositories);
            String repository = source.alias();
            AtomicReference<OrionDocument> current = new AtomicReference<>(
                    OrionDocument.withAccessControl(new AccessControl()));
            ConfigurationSecrets secrets = new ConfigurationSecrets(current::get, material);
            fixture.provider.proxies.activate(() -> new OrionDocumentRevision(Result.of(current.get()),
                    new VcRevision.Stored("r1")), secrets);
            assertThat(current.get().system().proxies()).isEmpty();
            fixture.keyPair.set(KeyPairGenerator.getInstance("EC").generateKeyPair());
            int authenticated = fixture.authentications.get();
            assertThatThrownBy(() -> fixture.provider.repositories.find(repository))
                    .isInstanceOf(BootstrapGitProxyException.class);
            assertThat(fixture.authentications).hasValue(authenticated);
        }
    }

    private OrionKeyMaterial material() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("password".toCharArray())) {
            OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                    testRuntime.pkcs12Store("password".toCharArray()),
                    new KeyMaterialCodec(options),
                    testRuntime.unstartedEvents()));
            try {
                material.generate("signing",
                        KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048));
                return material;
            } catch (Exception failure) {
                material.close();
                throw failure;
            }
        }
    }

    private final class Fixture implements AutoCloseable {
        private final SshServer server = SshServer.setUpDefaultServer();
        private final AtomicReference<KeyPair> keyPair = new AtomicReference<>(
                KeyPairGenerator.getInstance("EC").generateKeyPair());
        private final AtomicInteger authentications = new AtomicInteger();
        private final ProxyFixture provider;

        private Fixture() throws Exception {
            server.setHost("127.0.0.1");
            server.setPort(0);
            server.setKeyPairProvider((KeyPairProvider) session -> List.of(keyPair.get()));
            server.setPasswordAuthenticator((user, password, session) -> {
                authentications.incrementAndGet();
                return "git".equals(user) && "secret-password".equals(password);
            });
            server.setCommandFactory((channel, command) -> new UnknownCommand(command));
            server.start();
            provider = new ProxyFixture(GitStorage.inMemory(testRuntime.events()),
                    Map.of("SSH_PASSWORD", "secret-password"),
                    (location, peer, repository) -> {
                        try {
                            peer.refs();
                        } catch (GitClientException error) {
                            // UnknownCommand closes the channel without advertising any refs.
                            if (error.failure().kind() != GitClientFailure.Kind.UNEXPECTED_END_OF_STREAM) {
                                throw error;
                            }
                        }
                    }, (location, peer, repository, received, updates, atomic) -> List.of());
        }

        private String key() {
            return PublicKeyEntry.toString(keyPair.get().getPublic());
        }

        private BootstrapSourceConfig source(String keys) {
            BootstrapSourceConfig source = new BootstrapSourceConfig();
            source.setLocation("git+ssh://git@127.0.0.1:" + server.getPort() + "/repository.git");
            source.setAuth(keys == null
                    ? Map.of("credentialKind", "password", "credential", "env:SSH_PASSWORD")
                    : Map.of("credentialKind", "password", "credential", "env:SSH_PASSWORD", "knownHosts", keys));
            source.setPath("orion.xml");
            return source;
        }

        @Override
        public void close() throws Exception {
            try {
                provider.bootstrap.close();
            } finally {
                server.stop(true);
            }
        }
    }
}
