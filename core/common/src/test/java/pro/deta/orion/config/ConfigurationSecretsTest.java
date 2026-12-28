package pro.deta.orion.config;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import pro.deta.orion.event.OrionEventManager;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.ConfigurationSecretContext;
import pro.deta.orion.keymaterial.ConfigurationSecretEnvelope;
import pro.deta.orion.keymaterial.ConfigurationSecretEnvelopeCodec;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.v2.ConfigurationScope;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.ConfigurationSecretReference;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.OidcProvider;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.schema.orion.v2.RemoteAlias;
import pro.deta.orion.schema.orion.v2.RepositoryAddress;
import pro.deta.orion.schema.orion.v2.TeamId;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConfigurationSecretsTest {
    private static final RepositoryAddress REPOSITORY = RepositoryAddress.parse("acme/platform/api");
    private static final ConfigurationSecretReference REFERENCE = new ConfigurationSecretReference(
            ConfigurationSecretReference.Scope.REPOSITORY, "github-token");
    private static final KeyMaterialId CIPHER = new KeyMaterialId("configuration-v1", 1);
    private InMemoryBlobStorage material;
    private final OrionEventManager events = new OrionEventManager();
    private final AtomicReference<OrionDocument> current = new AtomicReference<>(document());
    private final AtomicReference<byte[]> cipherInput = new AtomicReference<>();
    private final AtomicReference<byte[]> cipherOutput = new AtomicReference<>();
    private OrionKeyMaterial keyMaterial;
    private ConfigurationSecrets secrets;

    @BeforeEach
    void open() throws Exception {
        events.onStart();
        java.security.KeyStore initial = java.security.KeyStore.getInstance("PKCS12");
        try (pro.deta.orion.keymaterial.KeyMaterialOptions settings = options();
                ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
            char[] password = settings.password();
            try {
                initial.load(null, password);
                initial.store(bytes, password);
                material = new InMemoryBlobStorage(bytes.toByteArray(), false, events);
            } finally {
                java.util.Arrays.fill(password, '\0');
            }
        }
        keyMaterial = OrionKeyMaterial.open(new KeyMaterialRepository(
                material,
                new KeyMaterialCodec(options()),
                events));
        secrets = resolver(keyMaterial);
    }

    @AfterEach
    void close() {
        try {
            if (keyMaterial != null) keyMaterial.close();
        } finally {
            events.onStop();
        }
    }

    @Test
    void preservesOidcProvidersWhenOrganizationAndRepositorySecretsChange() {
        ConfigurationScope organizationScope = ConfigurationScope.organization(REPOSITORY.organizationId());
        current.set(secrets.create(current.get(), organizationScope, "oidc-client", "original".toCharArray()));
        OrionDocument.Organization organization = current.get().organizations().getFirst();
        OidcProvider provider = new OidcProvider(
                "google", URI.create("https://accounts.google.com"), "client-id", "oidc-client",
                OidcProvider.DEFAULT_IDLE_TIMEOUT_SECONDS, 0);
        current.set(new OrionDocument(current.get().system(), List.of(new OrionDocument.Organization(
                organization.id(), organization.displayName(), organization.users(), organization.grants(),
                organization.roles(), organization.teams(), organization.secrets(), List.of(provider),
                        List.of(), organization.connections()))));

        current.set(secrets.replace(current.get(), organizationScope, "oidc-client", "replacement".toCharArray()));
        current.set(secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "repository-token".toCharArray()));

        assertThat(current.get().organizations().getFirst().oidcProviders()).containsExactly(provider);
        assertThat(secrets.resolve(REPOSITORY, new ConfigurationSecretReference(
                ConfigurationSecretReference.Scope.ORGANIZATION, "oidc-client")))
                .isEqualTo("replacement".toCharArray());
    }

    @Test
    void encryptsAndResolvesAfterXmlAndKeyMaterialReload() throws Exception {
        char[] input = "tøken-🔑\r\n".toCharArray();
        current.set(secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", input));
        assertThat(input).containsOnly('\0');
        assertThat(cipherInput.get()).containsOnly((byte) 0);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OrionDocumentCodec.write(current.get(), output);
        assertThat(output.toString(StandardCharsets.UTF_8)).doesNotContain("tøken");
        current.set(OrionDocumentCodec.read(new ByteArrayInputStream(output.toByteArray())));

        try (OrionKeyMaterial reopened = OrionKeyMaterial.open(new KeyMaterialRepository(
                material,
                new KeyMaterialCodec(options()),
                new OrionEventManager()))) {
            char[] resolved = resolver(reopened).resolve(REPOSITORY, REFERENCE);
            assertThat(resolved).isEqualTo("tøken-🔑\r\n".toCharArray());
            assertThat(cipherOutput.get()).containsOnly((byte) 0);
            resolved[0] = 'x';
            assertThat(resolver(reopened).resolve(REPOSITORY, REFERENCE))
                    .isEqualTo("tøken-🔑\r\n".toCharArray());
        }
    }

    @Test
    void resolvesAnOrganizationSecretOnlyThroughAnExistingDescendant() {
        current.set(secrets.create(current.get(), ConfigurationScope.organization(new OrganizationId("acme")),
                "github-token", "organization-token".toCharArray()));
        ConfigurationSecretReference organization = new ConfigurationSecretReference(
                ConfigurationSecretReference.Scope.ORGANIZATION, "github-token");

        assertThat(secrets.resolve(REPOSITORY, organization)).isEqualTo("organization-token".toCharArray());
        assertThatThrownBy(() -> secrets.resolve(RepositoryAddress.parse("other/platform/api"), organization))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> secrets.resolve(
                RepositoryAddress.parse("acme/platform/missing"), organization))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> secrets.resolve(REPOSITORY, REFERENCE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesEachEnvelopeWithItsExactWrappingKeyVersion() throws Exception {
        current.set(secrets.createSystem(current.get(), "github-token", "old-secret".toCharArray()));
        javax.crypto.KeyGenerator generator = javax.crypto.KeyGenerator.getInstance("AES");
        generator.init(256);
        KeyMaterialOperation rotation = keyMaterial.open(new VcRevision.Stored(keyMaterial.revision()));
        KeyMaterialId next = rotation.material(CIPHER).secretKey(generator.generateKey());
        rotation.commit(VcChangeDescription.EMPTY);
        assertThat(next.version()).isEqualTo(2);
        assertThat(secrets.resolveSystem("github-token")).isEqualTo("old-secret".toCharArray());

        byte[] plaintext = "new-secret".getBytes(StandardCharsets.UTF_8);
        String encoded;
        try {
            ConfigurationSecretEnvelope envelope =
                    keyMaterial.seal(keyMaterial.read(next).id(), plaintext,
                    new ConfigurationSecretContext("system/github-token", "credential"));
            encoded = new ConfigurationSecretEnvelopeCodec().serialize(envelope);
        } finally {
            java.util.Arrays.fill(plaintext, (byte) 0);
        }
        OrionDocument.SystemConfiguration system = current.get().system();
        current.set(new OrionDocument(new OrionDocument.SystemConfiguration(system.accessControl(),
                system.https(),
                List.of(new ConfigurationSecret("github-token", encoded)), system.proxies(),
                        system.connections(),
                system.oidcProviders(), system.invitations()), current.get().organizations()));
        assertThat(secrets.resolveSystem("github-token")).isEqualTo("new-secret".toCharArray());
    }

    @Test
    void keepsSystemCredentialsSeparateFromRepositoryResolution() {
        current.set(secrets.createSystem(current.get(), "github-token", "system-token".toCharArray()));

        assertThat(secrets.resolveSystem("github-token")).isEqualTo("system-token".toCharArray());
        assertThatThrownBy(() -> secrets.resolve(REPOSITORY, REFERENCE))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resolvesSystemCredentialFromTheSelectedSnapshotDespiteConcurrentReplacement() {
        OrionDocument selected = secrets.createSystem(current.get(), "proxy", "selected-token".toCharArray());
        current.set(secrets.replaceSystem(selected, "proxy", "new-token".toCharArray()));

        char[] value = secrets.resolveSystem(selected, "proxy");
        try {
            assertThat(value).isEqualTo("selected-token".toCharArray());
            assertThat(cipherOutput.get()).containsOnly((byte) 0);
        } finally {
            java.util.Arrays.fill(value, '\0');
        }
    }

    @Test
    void validatesTheSuppliedSnapshotAndClearsDecryptedBuffersWithoutPublishingIt() {
        OrionDocument candidate = secrets.createSystem(current.get(), "token", "candidate-token".toCharArray());
        secrets.validate(candidate);
        assertThat(cipherOutput.get()).containsOnly((byte) 0);
        assertThat(current.get().system().secrets()).isEmpty();
        OrionDocument corrupt = new OrionDocument(new OrionDocument.SystemConfiguration(
                candidate.system().accessControl(), candidate.system().https(),
                List.of(new ConfigurationSecret("renamed", candidate.system().secrets().getFirst().envelope())),
                List.of(), candidate.system().connections(),
                candidate.system().oidcProviders(), candidate.system().invitations()), candidate.organizations());
        assertThatThrownBy(() -> secrets.validate(corrupt)).isInstanceOf(IllegalStateException.class);
        assertThat(current.get().system().secrets()).isEmpty();
    }

    @Test
    void preservesProxyIdentityWhenCreatingAndRotatingSystemSecrets() {
        current.set(secrets.createSystem(current.get(), "bootstrap-token", "old-token".toCharArray()));
        GitProxyBinding proxy = new GitProxyBinding(new RemoteAlias("configuration"),
                new GitProxyBinding.Direct(URI.create("https://git.example/config"), GitCredentialKind.TOKEN,
                        Optional.of("bootstrap-token"), Optional.empty()), "main");
        OrionDocument before = current.get();
        current.set(new OrionDocument(new OrionDocument.SystemConfiguration(before.system().accessControl(),
                before.system().https(), before.system().secrets(), List.of(proxy),
                        before.system().connections(),
                before.system().oidcProviders(), before.system().invitations()), before.organizations()));

        current.set(secrets.createSystem(current.get(), "other-token", "other".toCharArray()));
        current.set(secrets.replaceSystem(current.get(), "bootstrap-token", "rotated-token".toCharArray()));

        assertThat(current.get().system().proxies()).containsExactly(proxy);
        char[] resolved = secrets.resolveSystem(proxy.secret(current.get().system()).orElseThrow());
        try {
            assertThat(resolved).isEqualTo("rotated-token".toCharArray());
        } finally {
            java.util.Arrays.fill(resolved, '\0');
        }
    }

    @Test
    void preservesOtherOwnersWhenReplacingSystemAndOrganizationSecrets() {
        ConfigurationScope organization = ConfigurationScope.organization(new OrganizationId("acme"));
        current.set(secrets.createSystem(current.get(), "github-token", "system-old".toCharArray()));
        current.set(secrets.create(current.get(), organization, "github-token", "org-old".toCharArray()));
        current.set(secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "repository-token".toCharArray()));
        OrionDocument previous = current.get();

        current.set(secrets.replaceSystem(current.get(), "github-token", "system-new".toCharArray()));
        assertThat(current.get().organizations()).isEqualTo(previous.organizations());
        current.set(secrets.replace(current.get(), organization, "github-token", "org-new".toCharArray()));

        assertThat(current.get().system().accessControl()).isEqualTo(previous.system().accessControl());
        assertThat(current.get().organizations().getFirst().teams())
                .isEqualTo(previous.organizations().getFirst().teams());
        assertThat(secrets.resolveSystem("github-token")).isEqualTo("system-new".toCharArray());
        assertThat(secrets.resolve(REPOSITORY, new ConfigurationSecretReference(
                ConfigurationSecretReference.Scope.ORGANIZATION, "github-token")))
                .isEqualTo("org-new".toCharArray());
        assertThat(secrets.resolve(REPOSITORY, REFERENCE)).isEqualTo("repository-token".toCharArray());
    }

    @Test
    void requiresExplicitReplacementAndObservesRotationWithoutRecreatingTheResolver() {
        OrionDocument initial = current.get();
        current.set(secrets.create(initial, ConfigurationScope.repository(REPOSITORY),
                "github-token", "old-token".toCharArray()));
        assertThat(initial).isEqualTo(document());
        char[] duplicate = "must-not-overwrite".toCharArray();
        assertThatThrownBy(() -> secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", duplicate)).isInstanceOf(IllegalArgumentException.class);
        assertThat(duplicate).containsOnly('\0');
        assertThat(secrets.resolve(REPOSITORY, REFERENCE)).isEqualTo("old-token".toCharArray());

        OrionDocument candidate = secrets.replace(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "new-token".toCharArray());
        assertThat(secrets.resolve(REPOSITORY, REFERENCE)).isEqualTo("old-token".toCharArray());
        current.set(candidate);
        assertThat(secrets.resolve(REPOSITORY, REFERENCE)).isEqualTo("new-token".toCharArray());
        assertThat(repository(current.get()).secrets()).hasSize(1);
    }

    @Test
    void rejectsReplacementOfAMissingSecretAndUnsupportedTeamOwnership() {
        char[] missing = "missing".toCharArray();
        assertThatThrownBy(() -> secrets.replace(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", missing)).isInstanceOf(IllegalArgumentException.class);
        assertThat(missing).containsOnly('\0');
        char[] team = "team".toCharArray();
        assertThatThrownBy(() -> secrets.create(current.get(), ConfigurationScope.team(
                new OrganizationId("acme"), new TeamId("platform")), "github-token", team))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(team).containsOnly('\0');
    }

    @Test
    void rejectsCopiedEnvelopesAcrossScopeAndIdentity() {
        current.set(secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "do-not-report".toCharArray()));
        String envelope = repository(current.get()).secrets().getFirst().envelope();
        OrionDocument.SystemConfiguration system = new OrionDocument.SystemConfiguration(
                current.get().system().accessControl(), current.get().system().https(),
                List.of(new ConfigurationSecret("github-token", envelope)), List.of(), current.get().system().connections(),
                current.get().system().oidcProviders(), current.get().system().invitations());
        current.set(new OrionDocument(system, current.get().organizations()));
        assertThatThrownBy(() -> secrets.resolveSystem("github-token"))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(failure -> assertSafe(failure, envelope, "do-not-report"));

        replaceStoredSecret(new ConfigurationSecret("renamed", envelope));
        assertThatThrownBy(() -> secrets.resolve(REPOSITORY, new ConfigurationSecretReference(
                ConfigurationSecretReference.Scope.REPOSITORY, "renamed")))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(failure -> assertSafe(failure, envelope, "do-not-report"));
    }

    @Test
    void authenticatesTheCompleteOwnerAddressForExistingRepositories() {
        current.set(secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "do-not-report".toCharArray()));
        OrionDocument.Organization original = current.get().organizations().getFirst();
        OrionDocument.Organization other = new OrionDocument.Organization(new OrganizationId("other"),
                original.displayName(), original.users(), original.grants(), original.roles(),
                original.teams(), original.secrets(), List.of(), List.of(), original.connections());
        current.set(new OrionDocument(current.get().system(), List.of(original, other)));

        assertThat(secrets.resolve(REPOSITORY, REFERENCE)).isEqualTo("do-not-report".toCharArray());
        assertThatThrownBy(() -> secrets.resolve(RepositoryAddress.parse("other/platform/api"), REFERENCE))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsPlaintextAndTamperedEnvelopesWithoutPrintingTheirContents() {
        current.set(secrets.create(current.get(), ConfigurationScope.repository(REPOSITORY),
                "github-token", "do-not-report".toCharArray()));
        String envelope = repository(current.get()).secrets().getFirst().envelope();
        int ciphertext = envelope.indexOf(".ciphertext=") + ".ciphertext=".length();
        char changed = envelope.charAt(ciphertext) == 'A' ? 'B' : 'A';
        String tampered = envelope.substring(0, ciphertext) + changed + envelope.substring(ciphertext + 1);
        for (String value : List.of("do-not-report", tampered)) {
            replaceStoredSecret(new ConfigurationSecret("github-token", value));
            assertThatThrownBy(() -> secrets.resolve(REPOSITORY, REFERENCE))
                    .isInstanceOf(IllegalStateException.class)
                    .satisfies(failure -> assertSafe(failure, value, "do-not-report"));
        }
    }

    @Test
    void rejectsInvalidUnicodeAndClearsTheSuppliedCharacters() {
        char[] input = {'s', 'e', 'c', 'r', 'e', 't', '\uD800'};
        assertThatThrownBy(() -> secrets.createSystem(current.get(), "github-token", input))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(input).containsOnly('\0');
        assertThat(current.get().system().secrets()).isEmpty();
    }

    @Test
    void rejectsAuthenticatedInvalidUtf8AndClearsTheDecryptedBuffer() throws Exception {
        String envelope = new ConfigurationSecretEnvelopeCodec().serialize(keyMaterial.seal(CIPHER,
                new byte[]{'r', 'a', 'w', '-', 's', 'e', 'c', 'r', 'e', 't', (byte) 0xc3},
                new ConfigurationSecretContext("repository/acme/platform/api/github-token", "credential")));
        replaceStoredSecret(new ConfigurationSecret("github-token", envelope));

        assertThatThrownBy(() -> secrets.resolve(REPOSITORY, REFERENCE))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(failure -> assertSafe(failure, envelope, "raw-secret"));
        assertThat(cipherOutput.get()).containsOnly((byte) 0);
    }

    private ConfigurationSecrets resolver(OrionKeyMaterial service) throws Exception {
        return new ConfigurationSecrets(current::get, new OrionKeyMaterial() {
            @Override
            public ConfigurationSecretEnvelope seal(KeyMaterialId descriptor, byte[] plaintext,
                    ConfigurationSecretContext context)
                    throws GeneralSecurityException {
                cipherInput.set(plaintext);
                return service.seal(descriptor, plaintext, context);
            }

            @Override
            public byte[] open(KeyMaterialId descriptor, ConfigurationSecretEnvelope envelope,
                    ConfigurationSecretContext context)
                    throws GeneralSecurityException {
                byte[] plaintext = service.open(descriptor, envelope, context);
                cipherOutput.set(plaintext);
                return plaintext;
            }
        });
    }

    private void replaceStoredSecret(ConfigurationSecret secret) {
        OrionDocument.Repository repository = repository(current.get());
        OrionDocument.Repository changed = new OrionDocument.Repository(
                repository.id(), repository.displayName(), repository.defaultBranch(),
                repository.remotes(), repository.grants(), repository.roles(), List.of(secret), repository.storage());
        OrionDocument.Organization organization = current.get().organizations().getFirst();
        OrionDocument.Team team = organization.teams().getFirst();
        current.set(new OrionDocument(current.get().system(), List.of(new OrionDocument.Organization(
                organization.id(), organization.displayName(), organization.users(), organization.grants(),
                organization.roles(), List.of(new OrionDocument.Team(team.id(), team.displayName(),
                team.grants(), team.roles(), List.of(changed))), organization.secrets(), List.of(), List.of(),
                        organization.connections()))));
    }

    private static OrionDocument.Repository repository(OrionDocument document) {
        return document.organizations().getFirst().teams().getFirst().repositories().getFirst();
    }

    private static OrionDocument document() {
        OrionDocument.Repository repository = new OrionDocument.Repository(
                "api", "API", "refs/heads/main",
                List.of(), List.of(), List.of(), List.of(), java.util.Optional.empty());
        return new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl()),
                List.of(new OrionDocument.Organization(new OrganizationId("acme"), "Acme", List.of(),
                List.of(), List.of(), List.of(new OrionDocument.Team(new TeamId("platform"), "Platform",
                List.of(), List.of(), List.of(repository))), List.of(), List.of(), List.of(), List.of())));
    }

    private static KeyMaterialOptions options() {
        return KeyMaterialOptions.pkcs12("test-material-password".toCharArray());
    }

    private static void assertSafe(Throwable failure, String... values) {
        StringWriter rendered = new StringWriter();
        failure.printStackTrace(new PrintWriter(rendered));
        assertThat(rendered.toString()).doesNotContain(values);
    }
}
