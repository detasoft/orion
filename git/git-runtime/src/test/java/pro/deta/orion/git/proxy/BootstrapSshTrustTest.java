package pro.deta.orion.git.proxy;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import pro.deta.orion.keymaterial.KeyMaterialOperation;

import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import pro.deta.orion.git.nativestorage.GitStorage;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.shell.UnknownCommand;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.util.Result;
import pro.deta.orion.git.client.GitClientOptions;
import pro.deta.orion.git.client.GitClientService;
import pro.deta.orion.git.client.GitClientTransportSession;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialId;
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

    @ParameterizedTest
    @CsvSource({"configuration,configuration", "material,keyMaterial"})
    void acceptsUnconfiguredKeyAndPrintsYamlForItsSource(String sourceId, String section) throws Exception {
        try (Fixture fixture = new Fixture()) {
            BootstrapSourceConfig source = fixture.source("");
            fixture.provider.bootstrap.initializeBootstrap(sourceId, source, fixture.provider.repositories);
            assertThat(fixture.authentications.get()).isPositive();
            assertThat(fixture.messages()).contains("not verified", "bootstrap:\n  " + section + ":",
                    "    auth:\n      knownHosts: |\n        " + fixture.key(), "SHA256:");
            assertThat(fixture.messages()).doesNotContain("secret-password");
            assertThat(source.getAuth().get("knownHosts")).isEmpty();
        }
    }

    @Test
    void rejectsMismatchAndPrintsBothExistingAndPresentedKeys() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String previous = PublicKeyEntry.toString(KeyPairGenerator.getInstance("EC")
                    .generateKeyPair().getPublic());
            assertThatThrownBy(() -> fixture.provider.bootstrap.initializeBootstrap(
                    "configuration", fixture.source(previous), fixture.provider.repositories))
                    .isInstanceOf(BootstrapGitProxyException.class);
            assertThat(fixture.authentications).hasValue(0);
            assertThat(fixture.messages()).contains("rejected", "configuration:", previous, fixture.key(),
                    "Verify", "SHA256:").doesNotContain("secret-password");
        }
    }

    @Test
    void acceptsConfiguredKeyWithoutTrustWarning() throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.provider.bootstrap.initializeBootstrap(
                    "configuration", fixture.source(fixture.key()), fixture.provider.repositories);
            assertThat(fixture.authentications.get()).isPositive();
            assertThat(fixture.messages()).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"configuration", "material"})
    void keepsAcceptedKeyInMemoryAfterActivation(String sourceId) throws Exception {
        try (Fixture fixture = new Fixture(); OrionKeyMaterial material = material()) {
            fixture.provider.bootstrap.initializeBootstrap(
                    sourceId, fixture.source(""), fixture.provider.repositories);
            String repository = sourceId.equals("configuration") ? "bootstrap-config" : "bootstrap-material-set";
            AtomicReference<OrionDocument> current = new AtomicReference<>(
                    OrionDocument.withAccessControl(new AccessControl()));
            ConfigurationSecrets secrets = new ConfigurationSecrets(current::get, material);
            fixture.events.list.clear();
            fixture.provider.proxies.activate(() -> new OrionDocumentRevision(Result.of(current.get()),
                    new VcRevision.Stored("r1")), secrets);
            assertThat(current.get().system().proxies()).isEmpty();
            fixture.keyPair.set(KeyPairGenerator.getInstance("EC").generateKeyPair());
            int authenticated = fixture.authentications.get();
            assertThatThrownBy(() -> fixture.provider.repositories.find(repository))
                    .isInstanceOf(BootstrapGitProxyException.class);
            assertThat(fixture.authentications).hasValue(authenticated);
            assertThat(fixture.messages()).contains("rejected");
        }
    }

    private OrionKeyMaterial material() throws Exception {
        KeyMaterialId signing = new KeyMaterialId("signing", 1);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("password".toCharArray())) {
            OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                    testRuntime.pkcs12Store("password".toCharArray()),
                    new KeyMaterialCodec(options),
                    testRuntime.unstartedEvents()));
            try {
                try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                    modification.generateKey("signing", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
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
        private final Logger logger = (Logger) LoggerFactory.getLogger(BootstrapGitTransportFactory.class);
        private final ListAppender<ILoggingEvent> events = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                if (event.getFormattedMessage().contains("[127.0.0.1]:" + server.getPort() + ";")) {
                    super.append(event);
                }
            }
        };
        private final ProxyFixture provider;

        private Fixture() throws Exception {
            events.start();
            logger.addAppender(events);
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
                    (location, transport, repository) -> {
                        try (GitClientTransportSession session = transport.open(GitClientService.UPLOAD_PACK,
                                location.remoteUri(), GitClientOptions.defaults())) {
                            // Opening the exchange exercises real SSH host verification and authentication.
                        }
                    }, (location, transport, repository, received, updates, atomic) -> List.of());
        }

        private String key() {
            return PublicKeyEntry.toString(keyPair.get().getPublic());
        }

        private BootstrapSourceConfig source(String keys) {
            BootstrapSourceConfig source = new BootstrapSourceConfig();
            source.setLocation("git+ssh://git@127.0.0.1:" + server.getPort() + "/repository.git");
            source.setAuth(Map.of("credentialKind", "password", "credential", "env:SSH_PASSWORD",
                    "knownHosts", keys));
            source.setPath("orion.xml");
            return source;
        }

        private String messages() {
            StringBuilder messages = new StringBuilder();
            for (ILoggingEvent event : events.list) {
                messages.append(event.getFormattedMessage()).append('\n');
            }
            return messages.toString();
        }

        @Override
        public void close() throws Exception {
            logger.detachAppender(events);
            events.stop();
            server.stop(true);
        }
    }
}
