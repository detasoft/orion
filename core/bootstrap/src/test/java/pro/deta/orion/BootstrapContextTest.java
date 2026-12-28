package pro.deta.orion;

import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.test.integration.git.FileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;
import pro.deta.orion.util.ConfigurationContext;

import pro.deta.orion.keymaterial.KeyMaterialOperation;

import pro.deta.orion.git.fileapi.GitBlobStorage;

import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import pro.deta.orion.event.OrionEventManager;

import pro.deta.orion.git.fileapi.GitFile;

import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.config.ConfigurationChanged;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.schema.orion.v2.OrionHttpsConfiguration;

import java.util.ArrayList;
import java.security.KeyPair;
import java.security.GeneralSecurityException;
import java.util.Set;

import pro.deta.orion.util.*;

import pro.deta.orion.event.type.OrionEvent;
import java.util.function.Consumer;

import org.eclipse.jgit.api.Git;
import com.sun.net.httpserver.HttpServer;
import pro.deta.orion.bootstrap.config.location.BootstrapConfigurationReader;

import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.config.OrionVersionedConfigurationStorage;
import pro.deta.orion.internal.ChangeMetadata;
import java.net.InetSocketAddress;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.acl.RootPasswordReset;
import pro.deta.orion.component.DaggerOrionComponent;
import pro.deta.orion.component.OrionComponent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.config.OrionConfigurationConcurrentUpdateException;
import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.git.s3.S3RepositorySource;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.bootstrap.config.SigningKeyReferenceConfig;
import pro.deta.orion.bootstrap.config.SshHostKeyReferenceConfig;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.schema.orion.v2.GitProxyBinding;
import pro.deta.orion.schema.orion.v2.GitCredentialKind;
import pro.deta.orion.schema.orion.v2.RemoteAlias;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.NEW;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.ERR;
import static pro.deta.orion.lifecycle.state.StandardStateDefinition.RUNNING;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class BootstrapContextTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String PASSWORD_ENV = "ORION_TEST_KEY_MATERIAL_PASSWORD";
    private static final Map<String, String> ENVIRONMENT = Map.of(PASSWORD_ENV, "correct-password");

    @TempDir
    private Path tempDir;

    private final GitStorage memory = GitStorage.inMemory(testRuntime.unstartedEvents());

    private GitStorage borrow(
            GitRepositories owner) {
        return backend(owner, false);
    }

    private GitStorage backend(
            GitRepositories owner, boolean closeOwner) {
        return new GitStorage() {
            @Override
            public OrionEventManager events() {
                return memory.events();
            }

            @Override
            public void close() {
                if (closeOwner) owner.close();
            }

            @Override
            public boolean exists(pro.deta.orion.schema.orion.v2.RepositoryName name) {
                return owner.isRegistered(name.value());
            }

            @Override
            public Result<NativeGitRepository> open(pro.deta.orion.schema.orion.v2.RepositoryName name) {
                return borrowed(owner.find(name.value()));
            }

            @Override
            public Result<NativeGitRepository> create(pro.deta.orion.schema.orion.v2.RepositoryName name) {
                Result<NativeGitRepository> result = memory.create(name);
                if (result instanceof Result.Success<NativeGitRepository> created) {
                    testRuntime.own(created.value());
                    owner.register(name.value(), created.value());
                }
                return borrowed(result);
            }
        };
    }

    private Result<NativeGitRepository> borrowed(Result<NativeGitRepository> result) {
        if (result instanceof Result.Failure<NativeGitRepository>) return result;
        NativeGitRepository repository = result.valueOrFailure("open test repository");
        return new Result.Success<>(new NativeGitRepository(repository.name(), repository.storage(),
                repository.index(), testRuntime.unstartedEvents()) {
            @Override
            public void close() {
            }
        });
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment) {
        return BootstrapContext.open(configuration, environment, false, testRuntime.unstartedEvents());
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            boolean createIfMissing) {
        return BootstrapContext.open(
                configuration,
                environment,
                createIfMissing,
                testRuntime.unstartedEvents());
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            GitRepositories owner) {
        return openContext(configuration, environment, backend(owner, true));
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            GitRepositories owner, boolean createIfMissing) {
        return openContext(configuration, environment, backend(owner, true), createIfMissing);
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            GitStorage backing) {
        return openContext(configuration, environment, backing, false);
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            GitStorage source, boolean createIfMissing) {
        OrionEventManager events = testRuntime.unstartedEvents();
        return new BootstrapContext(configuration, environment, createIfMissing,
                events, source, new S3Transport());
    }

    @Test
    void componentSharesTheBootstrapRegistryAndS3Transport() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(configuration, Map.of(
                "orion.xml", xml(), "material.p12", materialBytes(configuration)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            OrionComponent component = runtimeComponent(configuration, context, false);
            assertThat(component.nativeGitRepositoryProvider()).isSameAs(context.repositoryProvider());
            assertThat(component.s3Transport()).isSameAs(context.s3Transport());
        }
    }

    @Test
    void rejectsPlainXmlOutsideGit() throws Exception {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setLocation("localfile:orion.xml");
        Files.write(tempDir.resolve("orion.xml"), xml());
        assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT))
                .rootCause().hasMessage("Configuration requires a Git repository");
    }

    @Test
    void remoteConfigurationKeepsTheDefaultLocalSigningKey() throws Exception {
        BootstrapConfiguration configuration = configuration();
        byte[] expected;
        try (BootstrapContext local = openContext(configuration, ENVIRONMENT, true)) {
            OrionKeyMaterial keys = local.keyMaterial();
            expected = keys.read(keys.signingKey()).publicKey().getEncoded();
        }

        Upstream upstream = upstream("configuration", Map.of("orion.xml", xml()));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        try (Git ignored = upstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT)) {
            OrionKeyMaterial keys = context.keyMaterial();
            assertThat(keys.read(keys.signingKey()).publicKey().getEncoded()).isEqualTo(expected);
        }
        try (Git remote = Git.open(upstream.bare().toFile())) {
            assertThat(remote.getRepository().resolve("refs/heads/main:orion.xml")).isNotNull();
            assertThat(remote.getRepository().resolve("refs/heads/main:material.p12")).isNull();
        }
    }

    @Test
    void opensConfigurationAndMaterialFromOneLocalRepository() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of(
                        "orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)));
        String initialRevision = backend.find("orion").valueOrFailure("configuration repository")
                .refs().get("refs/heads/main");

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            String configurationRepository = context.repositoryProvider()
                    .find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("config").repositoryId().name();
            String materialRepository = context.repositoryProvider()
                    .find(RepositoryName.BOOTSTRAP_MATERIAL_SET).valueOrFailure("keys").repositoryId().name();

            assertThat(configurationRepository).isEqualTo("orion");
            assertThat(materialRepository).isEqualTo(configurationRepository);
            assertThat(context.repositoryProvider().registeredNames()).isEmpty();
            assertThat(context.repositoryProvider().find("bootstrap-config")
                    .valueOrFailure("configuration repository").refs().get("refs/heads/main"))
                    .isEqualTo(initialRevision);
            assertThat(context.keyMaterial().signingKey().alias()).isNotBlank();
            assertThat(context.keyMaterial().contains(context.keyMaterial().signingKey())).isTrue();
        }
        assertThatThrownBy(() -> backend.find("orion")).hasMessageContaining("closed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"configuration", "material"})
    void pinnedConfigurationReadsRemainIndependentOfLaterBootstrapSourceUpdates(String delayedInput)
            throws Exception {
        BootstrapConfiguration configuration = configuration();
        OrionDocument first = OrionDocument.withAccessControl(new AccessControl());
        GitRepositories backend = repositoryWith(configuration, Map.of(
                "orion.xml", xml(), "material.p12", materialBytes(configuration)));
        NativeGitRepository repository = backend.find("orion").valueOrFailure("seeded repository");
        String firstCommit = repository.refs().get("refs/heads/main");
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            OrionDocument updated = first.replaceAccessControl(new AccessControl(
                    List.of(new User("later-user", null, null, null, List.of(), List.of(), List.of())),
                    List.of(), List.of()));
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            OrionDocumentCodec.write(updated, output);
            FileTestSupport.initialize(repository, "refs/heads/main");
            try (GitFileAccess access =
                    repository.ref("refs/heads/main").open()) {
                access.entry("configuration".equals(delayedInput) ? "orion.xml" : "material.p12").write(
                        "configuration".equals(delayedInput)
                                ? output.toByteArray()
                                : bytes("replaced material"));
                VcRevision.Stored commit = access.commit(
                        new VcChangeDescription(
                                VcChangeAuthor.EMPTY, "advance bootstrap source"));
                repository.ref("refs/heads/main").update(access.baseRevision(), commit);
            }

            OrionVersionedConfigurationStorage storage = context.configurationStorage();
            assertThat(storage.load(new VcRevision.Stored(firstCommit)).result()
                    .valueOrFailure("Cannot read configuration document")).isEqualTo(first);
            assertThat(storage.load().result().valueOrFailure("Cannot read configuration document"))
                    .isEqualTo("configuration".equals(delayedInput) ? updated : first);
            byte[] payload = bytes("already loaded material");
            assertThat(context.keyMaterial().verify(context.keyMaterial().signingKey(), payload,
                    context.keyMaterial().sign(context.keyMaterial().signingKey(), payload))).isTrue();
        }
    }

    @Test
    void reloadsDefaultSshHostKeysWithoutReplacingThem() throws Exception {
        BootstrapConfiguration configuration = configuration();
        List<byte[]> publicKeys = new ArrayList<>();
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, true)) {
            context.configurationStorage().save(context.configurationStorage().load().revision(),
                    OrionDocumentCodec.read(new ByteArrayInputStream(xml())),
                    new ChangeMetadata(UserEmail.EMPTY, "initial ACL"));
            context.keyMaterial().prepareSshHostKeys(List.of());
            for (KeyPair pair : context.keyMaterial().sshHostKeyPairs(List.of())) {
                publicKeys.add(pair.getPublic().getEncoded());
            }
        }
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT)) {
            assertThat(context.keyMaterial().sshHostKeyPairs(List.of()))
                    .extracting(pair -> pair.getPublic().getEncoded()).containsExactlyElementsOf(publicKeys);
        }
    }

    @Test
    void selectsExactSshAliasesWithoutOrderingDifferentEntries() throws Exception {
        BootstrapConfiguration configuration = configuration();
        KeyMaterialId first = new KeyMaterialId("node-a-rsa-v1", 1);
        KeyMaterialId latest = new KeyMaterialId("node-a-rsa-v3", 1);
        KeyMaterialId other = new KeyMaterialId("node-b-rsa-v4", 1);
        List<KeyMaterialId> stored = List.of(first, latest, other);
        GitRepositories backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", materialBytes(configuration, stored)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, borrow(backend))) {
            byte[] latestPublic = context.keyMaterial().read(latest).publicKey().getEncoded();
            byte[] firstPublic = context.keyMaterial().read(first).publicKey().getEncoded();
            assertThat(context.keyMaterial().sshHostKeyPairs(List.of(latest.alias())))
                    .extracting(pair -> pair.getPublic().getEncoded()).containsExactly(latestPublic);
            assertThatThrownBy(() -> context.keyMaterial().prepareSshHostKeys(List.of("node-a-rsa")))
                    .isInstanceOf(GeneralSecurityException.class);
            assertThat(context.keyMaterial().sshHostKeyPairs(List.of("node-a-rsa-v1")))
                    .extracting(pair -> pair.getPublic().getEncoded()).containsExactly(firstPublic);
            assertThat(context.keyMaterial().sshHostKeyPairs(List.of(latest.alias(), first.alias())))
                    .extracting(pair -> pair.getPublic().getEncoded())
                    .containsExactly(latestPublic, firstPublic);
            assertThat(context.keyMaterial().sshHostKeyPairs(List.of())).hasSize(3);

            assertThatThrownBy(() -> context.keyMaterial().prepareSshHostKeys(List.of("missing")))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("missing");
        }
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThat(context.keyMaterial().sshHostKeyPairs(List.of())).hasSize(3);
        }
    }

    @Test
    void doesNotResolveAMissingConcreteSshAliasAsALogicalAlias() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12",
                        materialBytes(configuration, List.of(new KeyMaterialId("node-a-rsa-v1-v3", 1)))));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThatThrownBy(() -> context.keyMaterial().prepareSshHostKeys(List.of("node-a-rsa-v1")))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("node-a-rsa-v1");
        }
    }

    @Test
    void sshSelectionStopsReturningDeletedMaterial() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", materialBytes(configuration)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend, true)) {
            context.keyMaterial().prepareSshHostKeys(List.of());
            List<String> selected = List.of("ssh-host-ec-v1");
            assertThat(context.keyMaterial().sshHostKeyPairs(selected)).hasSize(1);
            KeyMaterialId removed = context.keyMaterial().read(
                    new pro.deta.orion.keymaterial.KeyMaterialId("ssh-host-ec-v1", 1)).id();
            try (KeyMaterialOperation modification =
                    context.keyMaterial()
                            .open(new VcRevision.Stored(context.keyMaterial().revision()))) {
                modification.delete(removed);
                modification.commit(VcChangeDescription.EMPTY);
            }
            assertThatThrownBy(() -> context.keyMaterial().sshHostKeyPairs(selected))
                    .isInstanceOf(GeneralSecurityException.class);
        }
    }

    @Test
    void publishesDefaultSshHostKeysAsOneMaterialRevision() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", materialBytes(configuration)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            String before = context.keyMaterial().revision();
            context.keyMaterial().prepareSshHostKeys(List.of());
            String saved = context.keyMaterial().revision();
            assertThat(saved).isEqualTo(orion(backend).refs().get("refs/heads/main"))
                    .isNotEqualTo(before);
            context.keyMaterial().prepareSshHostKeys(List.of());
            assertThat(context.keyMaterial().revision()).isEqualTo(saved);
        }
    }

    @Test
    void rejectsAnUnresolvedExplicitSshHostKeyWhenSelectingHostKeys() throws Exception {
        BootstrapConfiguration configuration = configuration();
        SshHostKeyReferenceConfig reference = new SshHostKeyReferenceConfig();
        reference.setAlias("missing-ssh-host-key");
        configuration.getTransport().getSsh().setHostKeys(List.of(reference));
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of(
                        "orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)));

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThatThrownBy(() -> context.keyMaterial().prepareSshHostKeys(List.of(
                    reference.getAlias())))
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("missing-ssh-host-key");
        }
        assertThatThrownBy(() -> backend.find("orion")).hasMessageContaining("closed");
    }

    @Test
    void keepsExistingRuntimeWhenConfigurationReferencesUnstagedSigningMaterial() throws Exception {
        BootstrapConfiguration initial = configuration();
        try (GitRepositories backend = repositoryWith(
                initial,
                Map.of("orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(initial)))) {
            BootstrapConfiguration next = configuration();
            next.getBootstrap().getKeyMaterial().getServerSigning()
                    .setActive(new SigningKeyReferenceConfig("server-signing-v2", 1));
            next.getBootstrap().getKeyMaterial().getServerSigning()
                    .setVerification(List.of(new SigningKeyReferenceConfig("server-signing-v1", 1)));
            byte[] payload = bytes("bootstrap-rotation");
            byte[] oldSignature;

            try (BootstrapContext current = openContext(initial, ENVIRONMENT, borrow(backend))) {
                oldSignature = current.keyMaterial().sign(current.keyMaterial().signingKey(), payload);
                assertThatThrownBy(() -> openContext(next, ENVIRONMENT, borrow(backend)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Bootstrap inputs are unavailable or invalid")
                        .rootCause()
                        .hasMessageContaining("server-signing-v2");
                assertThat(current.keyMaterial().verify(current.keyMaterial().signingKey(),
                        payload, oldSignature)).isTrue();

                KeyMaterialId staged = new KeyMaterialId("server-signing-v2", 1);
                try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("correct-password".toCharArray());
                     OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                             materialStorage(backend),
                             new KeyMaterialCodec(options),
                             testRuntime.unstartedEvents()))) {
                    try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                        modification.material("server-signing-v2", Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                                KeyMaterialAlgorithm.RSA).generate(2048);
                        modification.commit(VcChangeDescription.EMPTY);
                    }
                }

                try (BootstrapContext activated = openContext(next, ENVIRONMENT, borrow(backend))) {
                    assertThat(activated.keyMaterial().signingKey().alias())
                            .isEqualTo("server-signing-v2");
                    assertThat(activated.keyMaterial().verify(activated.keyMaterial().verificationKeys().get(1),
                            payload, oldSignature)).isTrue();
                }
            }

            try (BootstrapContext restored = openContext(initial, ENVIRONMENT, borrow(backend))) {
                assertThat(restored.keyMaterial().signingKey().alias()).isEqualTo("server-signing-v1");
                assertThat(restored.keyMaterial().verify(restored.keyMaterial().signingKey(),
                        payload, oldSignature)).isTrue();
            }
        }
    }

    @Test
    void doesNotRecreateLostMaterialForConfigurationWithRetainedIdentity() throws Exception {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getKeyMaterial().getServerSigning()
                .setActive(new SigningKeyReferenceConfig("server-signing-v2", 1));
        configuration.getBootstrap().getKeyMaterial().getServerSigning()
                .setVerification(List.of(new SigningKeyReferenceConfig("server-signing-v1", 1)));
        try (GitRepositories backend = repositoryWith(
                configuration, Map.of("orion.xml", bytes("configuration")))) {
            assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(backend)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Bootstrap inputs are unavailable or invalid")
                    .rootCause()
                    .hasMessageContaining("Bootstrap source path is unavailable: material");
            VcRevision materialRevision = materialRevision(backend);
            assertThat(materialRevision)
                    .isEqualTo(new VcRevision.Stored(orion(backend).refs().get("refs/heads/main")));
        }
    }

    @Test
    void restoresPinnedConfigurationAndMaterialBytesWithoutChangingSigningIdentity() throws Exception {
        BootstrapConfiguration configuration = configuration();
        try (GitRepositories source = repositoryWith(
                configuration,
                Map.of("orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)))) {
            byte[] payload = bytes("restored-identity");
            byte[] signature;
            try (BootstrapContext original = openContext(configuration, ENVIRONMENT, borrow(source))) {
                signature = original.keyMaterial().sign(original.keyMaterial().signingKey(), payload);
            }
            NativeGitRepository savedRepository = source.find("orion").valueOrFailure("repository");
            Map<String, byte[]> backup =
                    Map.of(
                            "orion.xml",
                            savedRepository.ref("refs/heads/main").read(
                                            file -> file.entry("orion.xml").readBytes()),
                            "material.p12",
                            savedRepository.ref("refs/heads/main").read(
                                            file -> file.entry("material.p12").readBytes()));
            assertThat(source.find("orion").valueOrFailure("repository").refs()).containsKey("refs/heads/main");

            try (GitRepositories incomplete = repositoryWith(
                    configuration, Map.of("orion.xml", backup.get("orion.xml")))) {
                assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(incomplete)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Bootstrap inputs are unavailable or invalid");
                VcRevision materialRevision = materialRevision(incomplete);
                assertThat(materialRevision)
                        .isEqualTo(new VcRevision.Stored(orion(incomplete).refs().get("refs/heads/main")));

                try (GitRepositories restored = repositoryWith(configuration, backup)) {
                    try (BootstrapContext runtime = openContext(configuration, ENVIRONMENT, borrow(restored))) {
                        assertThat(runtime.keyMaterial().signingKey().alias())
                                .isEqualTo("server-signing-v1");
                        assertThat(runtime.keyMaterial().verify(runtime.keyMaterial().signingKey(),
                                payload, signature)).isTrue();
                    }
                }
            }
        }
    }

    @Test
    void resolvesRemoteConfigurationAndMaterialThroughOneHiddenProxy() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("shared", Map.of(
                "orion.xml", bytes("configuration"),
                "material.p12", materialBytes(configuration)));
        String location = "git+" + upstream.bare().toUri();
        configuration.getBootstrap().getConfiguration().setLocation(location);
        configuration.getBootstrap().getKeyMaterial().setLocation(location);
        GitStorage backend = GitStorage.inMemory(testRuntime.unstartedEvents());
        try {
            try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
                NativeGitRepository configRepo = context.repositoryProvider()
                        .find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("config");
                String configurationRepository = configRepo.repositoryId().name();
                NativeGitRepository keysRepo = context.repositoryProvider()
                        .find(RepositoryName.BOOTSTRAP_MATERIAL_SET).valueOrFailure("keys");
                String materialRepository = keysRepo.repositoryId().name();

                assertThat(materialRepository).isEqualTo(configurationRepository);
                assertThat(context.gitRepositoryFactory().backingExists(configurationRepository, backend))
                        .isTrue();
                assertThat(configRepo.eventSource())
                        .isSameAs(keysRepo.eventSource());
                assertThat(context.repositoryProvider().registeredNames()).doesNotContain(configurationRepository);
            }
        } finally {
            upstream.git().close();
        }
    }

    @Test
    void supportsIndependentRemoteConfigurationAndMaterialRepositories() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream configurationUpstream = upstream(
                "configuration",
                Map.of("orion.xml", bytes("configuration")));
        Upstream materialUpstream = upstream(
                "material",
                Map.of("material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getConfiguration().setLocation(
                "git+" + configurationUpstream.bare().toUri());
        configuration.getBootstrap().getKeyMaterial().setLocation(
                "git+" + materialUpstream.bare().toUri());
        GitStorage backend = GitStorage.inMemory(testRuntime.unstartedEvents());
        try {
            try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
                NativeGitRepository configRepo = context.repositoryProvider()
                        .find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("config");
                String configurationRepository = configRepo.repositoryId().name();
                NativeGitRepository keysRepo = context.repositoryProvider()
                        .find(RepositoryName.BOOTSTRAP_MATERIAL_SET).valueOrFailure("keys");
                String materialRepository = keysRepo.repositoryId().name();

                assertThat(materialRepository).isNotEqualTo(configurationRepository);
                assertThat(context.gitRepositoryFactory().backingExists(configurationRepository, backend))
                        .isTrue();
                assertThat(context.gitRepositoryFactory().backingExists(materialRepository, backend)).isTrue();
                assertThat(configRepo.eventSource())
                        .isNotSameAs(keysRepo.eventSource());
                assertThat(context.repositoryProvider().registeredNames()).isEmpty();
            }
        } finally {
            configurationUpstream.git().close();
            materialUpstream.git().close();
        }
    }

    @Test
    void selectsS3StorageAndPreservesFileDefault() {
        BootstrapConfiguration configuration = configuration();
        assertThat(new BootstrapConfiguration().getStorage().getLocation()).isEqualTo("file:orion/repos");
        assertThat(new BootstrapConfiguration().getStorage().getEndpoint()).isNull();
        try (S3Transport transport = new S3Transport();
             GitStorage local = BootstrapContext.defaultStorage(configuration, ENVIRONMENT,
                     testRuntime.unstartedEvents(), transport)) {
            assertThat(local).isNotInstanceOf(S3RepositorySource.class);
            configuration.getStorage().setLocation("s3://bucket/repositories");
            configuration.getStorage().setAuth(Map.of("accessKeyId", "test", "secretAccessKey", "env:S3_SECRET"));
            try (GitStorage remote = BootstrapContext.defaultStorage(configuration, Map.of("S3_SECRET", "test"),
                    testRuntime.unstartedEvents(), transport)) {
                assertThat(remote).isInstanceOf(S3RepositorySource.class);
            }
        }
    }

    @Test
    void validatesTheEndpointBoundFromYaml() throws Exception {
        Path yaml = tempDir.resolve("s3-invalid-endpoint.yml");
        Files.writeString(yaml, """
                storage:
                  location: s3://bucket/repositories
                  endpoint: file:/tmp/not-an-s3-endpoint
                  auth:
                    accessKeyId: test
                    secretAccessKey: env:S3_SECRET
                """);
        BootstrapConfiguration configuration = new BootstrapConfigurationReader(yaml.toString()).readConfiguration();
        assertThat(configuration.getStorage().getEndpoint()).isEqualTo("file:/tmp/not-an-s3-endpoint");
        assertThatThrownBy(() -> openContext(configuration, Map.of("S3_SECRET", "test")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("S3 endpoint");
    }

    @Test
    void usesTheEndpointBoundFromYamlForS3Requests() throws Exception {
        HttpServer endpoint = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        endpoint.createContext("/bucket/", exchange -> {
            requests.incrementAndGet();
            byte[] missing = "<Error><Code>NoSuchKey</Code></Error>".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/xml");
            exchange.sendResponseHeaders(404, missing.length);
            exchange.getResponseBody().write(missing);
            exchange.close();
        });
        endpoint.start();
        try {
            String url = "http://127.0.0.1:" + endpoint.getAddress().getPort();
            Path yaml = tempDir.resolve("s3-endpoint.yml");
            Files.writeString(yaml, """
                    storage:
                      location: s3://bucket/repositories
                      endpoint: %s
                      auth:
                        region: eu-west-1
                        accessKeyId: test
                        secretAccessKey: env:S3_SECRET
                    """.formatted(url));
            BootstrapConfiguration configuration = new BootstrapConfigurationReader(yaml.toString())
                    .readConfiguration();
            assertThat(configuration.getStorage().getEndpoint()).isEqualTo(url);
            try (S3Transport transport = new S3Transport();
                 GitStorage backend = BootstrapContext.defaultStorage(configuration, Map.of("S3_SECRET", "test"),
                         testRuntime.unstartedEvents(), transport)) {
                assertThat(backend.open(RepositoryName.parse("missing")))
                        .isInstanceOf(Result.Failure.class);
                assertThat(backend.exists(RepositoryName.parse("missing")))
                        .isFalse();
                assertThat(requests.get()).isEqualTo(2);
            }
            Files.writeString(yaml, Files.readString(yaml).replace("  endpoint: " + url + "\n", ""));
            configuration = new BootstrapConfigurationReader(yaml.toString()).readConfiguration();
            try (S3Transport transport = new S3Transport();
                 GitStorage ignored = BootstrapContext.defaultStorage(configuration, Map.of("S3_SECRET", "test"),
                         testRuntime.unstartedEvents(), transport)) {
                assertThat(configuration.getStorage().getEndpoint()).isNull();
            }
        } finally {
            endpoint.stop(0);
        }
    }

    @Test
    void closesStorageWhenBaseDirectoryResolutionFailsBeforeFactoryCreation() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().setBaseDir("env:MISSING_BASE_DIR");
        GitRepositories owner = new GitRepositories();
        assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, owner))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("Environment variable MISSING_BASE_DIR is not set");
        assertThatThrownBy(owner::registeredNames).hasMessageContaining("closed");
    }

    @Test
    void closesOwnedS3BackendWhenBootstrapFails() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setPath("");
        GitStorage backend =
                S3RepositorySource.standalone("s3://bucket/repositories", null,
                        Map.of("accessKeyId", "test", "secretAccessKey", "env:S3_SECRET"),
                        Map.of("S3_SECRET", "test"), testRuntime.unstartedEvents());
        assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, backend))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("Bootstrap source path must not be blank");
        assertThatThrownBy(() -> backend.exists(RepositoryName.parse("orion"))).hasMessageContaining("closed");
        backend.close();
    }

    @Test
    void rejectsUnsupportedRepositoryStorageOnFirstStart() {
        BootstrapConfiguration configuration = configuration();
        String location = "unsupported://bucket/repositories";
        configuration.getStorage().setLocation(location);

        assertThatThrownBy(() -> {
            try (BootstrapContext ignored = openContext(configuration, ENVIRONMENT, true)) {
                // Close material if an invalid configuration unexpectedly starts.
            }
        }).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Unsupported repository storage location: " + location);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" "})
    void rejectsMissingRepositoryStorageEnvironmentOnFirstStart(String directory) {
        BootstrapConfiguration configuration = configuration();
        String variable = "ORION_TEST_REPOSITORY_DIR";
        configuration.getStorage().setLocation("env:" + variable);
        Map<String, String> environment = new LinkedHashMap<>(ENVIRONMENT);
        if (directory != null) {
            environment.put(variable, directory);
        }

        assertThatThrownBy(() -> {
            try (BootstrapContext ignored = openContext(configuration, environment, true)) {
                // Close material if an invalid configuration unexpectedly starts.
            }
        }).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Environment variable " + variable + " is not set");
    }

    @Test
    void initializesEmptyDiskStorageAndRestartsWithTheSameIdentity() throws Exception {
        BootstrapConfiguration configuration = configuration();
        byte[] payload = bytes("first-start-identity");
        byte[] signature;
        String keyId;

        assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT))
                .isInstanceOf(IllegalStateException.class)
                .rootCause()
                .hasMessageContaining("Cannot open Git repository");

        try (BootstrapContext initialized = openContext(configuration, ENVIRONMENT, true)) {
            keyId = initialized.keyMaterial().signingKey().alias();
            signature = initialized.keyMaterial().sign(initialized.keyMaterial().signingKey(), payload);
            OrionComponent component = runtimeComponent(configuration, initialized, true);
            try {
                assertThat(component.orionApplicationLifecycle().runApplication()).isEqualTo(RUNNING);
                assertThat(initialized.keyMaterial().sshHostKeyPairs(List.of())).isEmpty();
            } finally {
                component.orionApplicationLifecycle().shutdownApplication();
                testRuntime.close();
            }
        }

        try (BootstrapContext restarted = openContext(configuration, ENVIRONMENT)) {
            assertThat(restarted.keyMaterial().signingKey().alias()).isEqualTo(keyId);
            assertThat(restarted.keyMaterial().verify(restarted.keyMaterial().signingKey(),
                    payload, signature)).isTrue();
            OrionComponent component = runtimeComponent(configuration, restarted, false);
            try {
                assertThat(component.orionApplicationLifecycle().runApplication()).isEqualTo(RUNNING);
            } finally {
                component.orionApplicationLifecycle().shutdownApplication();
                testRuntime.close();
            }
        }
    }

    @Test
    void createsMissingRepositoryMaterialBeforeRuntimeConstruction() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of("orion.xml", bytes("configuration")));

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend, true)) {
            NativeGitRepository repository = backend.find("orion").valueOrFailure("repository");
            byte[] material =
                    repository.ref("refs/heads/main").read(
                                    file -> file.entry("material.p12").readBytes());

            assertThat(context.keyMaterial().signingKey().alias()).isNotBlank();
            assertThat(material).isNotEmpty();
        }
    }

    @Test
    void leavesExistingEmptyGitKeyStoreUntouchedWhenCreationIsAllowed() throws Exception {
        BootstrapConfiguration configuration = configuration();
        byte[] empty = pro.deta.orion.test.util.OrionTestRuntime.pkcs12Content(
                ENVIRONMENT.get(PASSWORD_ENV).toCharArray());
        try (GitRepositories backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", empty))) {
            VcRevision before = materialRevision(backend);
            assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(backend), true))
                    .hasCauseInstanceOf(GeneralSecurityException.class);
            assertThat(materialRevision(backend)).isEqualTo(before);
        }
    }

    @Test
    void rejectsMissingRepositoryMaterialWithoutExplicitCreationRequest() throws Exception {
        BootstrapConfiguration configuration = configuration();
        try (GitRepositories backend = repositoryWith(
                configuration, Map.of("orion.xml", bytes("configuration")))) {
            assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(backend)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Bootstrap inputs are unavailable or invalid");
            VcRevision materialRevision = materialRevision(backend);
            assertThat(materialRevision)
                    .isEqualTo(new VcRevision.Stored(orion(backend).refs().get("refs/heads/main")));
        }
    }

    @Test
    void preservesSpecificKeyMaterialFailureAsCause() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of(
                        "orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)));

        assertThatThrownBy(() -> openContext(configuration, Map.of(), backend))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap inputs are unavailable or invalid")
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .cause()
                .hasMessage("Environment variable is not set: " + PASSWORD_ENV);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void initializesExternalLocalConfigurationAndKeepsCommitHistory(boolean fileUri) throws Exception {
        BootstrapConfiguration configuration = configuration();
        Path directory = tempDir.resolve("external-acl.git");
        configuration.getBootstrap().getConfiguration().setLocation(
                fileUri ? directory.toUri().toString() : directory.toString());
        try (GitRepositories backend = repositoryWith(configuration,
                Map.of("material.p12", materialBytes(configuration)))) {
            VcRevision firstRevision;
            assertBootstrapFailure(() -> openContext(configuration, ENVIRONMENT, borrow(backend)));
            assertThat(directory).doesNotExist();
            try (BootstrapContext context = openContext(configuration, ENVIRONMENT, borrow(backend), true)) {
                assertThat(context.repositoryProvider().isRegistered(RepositoryName.BOOTSTRAP_CONFIG)).isTrue();
                OrionVersionedConfigurationStorage storage = context.configurationStorage();
                storage.save(
                        new VcRevision.Absent(),
                        OrionDocumentCodec.read(new ByteArrayInputStream(xml())),
                        new ChangeMetadata(UserEmail.EMPTY, "initial ACL"));
                OrionDocumentRevision first = storage.load();
                firstRevision = first.revision();
                OrionDocument updated =
                        first.result().valueOrFailure("Cannot read configuration document")
                                .replaceAccessControl(
                                        new AccessControl(
                                                List.of(
                                                        new User(
                                                                "updated-user",
                                                                null,
                                                                null,
                                                                null,
                                                                List.of(),
                                                                List.of(),
                                                                List.of())),
                                                List.of(),
                                                List.of()));
                storage.save(
                        first.revision(),
                        updated,
                        new ChangeMetadata(UserEmail.EMPTY, "update configuration"));
                assertThat(
                                storage.load()
                                        .revision())
                        .isNotEqualTo(firstRevision);
                assertThatThrownBy(
                                () ->
                                        storage.save(
                                                first.revision(),
                                                first.result()
                                                        .valueOrFailure("Cannot read configuration document"),
                                                new ChangeMetadata(
                                                        UserEmail.EMPTY, "stale update")))
                        .isInstanceOf(OrionConfigurationConcurrentUpdateException.class);
            }
            try (Git git = Git.open(directory.toFile())) {
                assertThat(git.log().add(git.getRepository().resolve("refs/heads/main")).call()).hasSize(2);
            }
            try (BootstrapContext reopened = openContext(configuration, ENVIRONMENT, borrow(backend))) {
                OrionVersionedConfigurationStorage storage = reopened.configurationStorage();
                assertThat(
                                storage.load()
                                        .revision())
                        .isNotEqualTo(firstRevision);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"file://other-host/acl.git", "file:/acl.git?ref=main", "file:/acl.git#main"})
    void rejectsAmbiguousExternalFileLocationsBeforeOpeningTheRepository(String location) {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setLocation(location);
        assertBootstrapFailure(() -> openContext(configuration, ENVIRONMENT,
                GitStorage.inMemory(testRuntime.unstartedEvents())));
    }

    @Test
    void openingMissingLocalConfigurationDoesNotCreateItsRepository() {
        BootstrapConfiguration configuration = configuration();

        assertBootstrapFailure(() -> openContext(configuration, ENVIRONMENT));
        try (GitStorage storage = GitStorage.file(
                new ConfigurationContext(configuration).getFileGitStoragePath(), testRuntime.unstartedEvents())) {
            assertThat(storage.exists(RepositoryName.parse("orion"))).isFalse();
        }
    }

    @Test
    void rejectsMissingDirectConfigurationBeforeRuntimeConstruction() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setLocation(
                tempDir.resolve("configuration-root").toUri().toString());

        assertBootstrapFailure(() -> openContext(
                configuration,
                ENVIRONMENT,
                GitStorage.inMemory(testRuntime.unstartedEvents())));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "configuration,configuration",
            "file:configuration,configuration",
            "file:configuration%20root,configuration root"})
    void publishesTheValidatedDirectConfigurationRoot(String location, String directory) throws Exception {
        BootstrapConfiguration configuration = configuration();
        Path baseDirectory = tempDir.toRealPath().resolve("runtime");
        Path configurationRoot = baseDirectory.resolve(directory);
        Files.createDirectories(configurationRoot);
        seedExternalConfiguration(configurationRoot, xml());
        configuration.getBootstrap().setBaseDir(baseDirectory.toString());
        configuration.getBootstrap().getConfiguration().setLocation(location);
        configuration.getBootstrap().getConfiguration().setPath("./orion.xml");
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of("material.p12", materialBytes(configuration)));

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThat(context.repositoryProvider().isRegistered(RepositoryName.BOOTSTRAP_CONFIG)).isTrue();
            assertThat(context.configurationStorage().load().result().valueOrFailure("configuration"))
                    .isEqualTo(OrionDocument.withAccessControl(new AccessControl()));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "false,false", "false,true", "true,false", "true,true"})
    @org.junit.jupiter.api.condition.EnabledOnOs({
            org.junit.jupiter.api.condition.OS.LINUX, org.junit.jupiter.api.condition.OS.MAC})
    void rejectsDirectConfigurationSymlinks(boolean directoryLink, boolean dangling)
            throws Exception {
        BootstrapConfiguration configuration = configuration();
        Path root = Files.createDirectory(tempDir.resolve("configuration"));
        Path outside = tempDir.resolve("outside");
        if (!dangling) {
            Files.createDirectory(outside);
            Files.writeString(outside.resolve("orion.xml"), "configuration");
        }
        if (directoryLink) {
            Files.createSymbolicLink(root.resolve("config"), outside);
        } else {
            Files.createDirectory(root.resolve("config"));
            Files.createSymbolicLink(root.resolve("config/orion.xml"), outside.resolve("orion.xml"));
        }
        configuration.getBootstrap().getConfiguration().setLocation(root.toString());
        configuration.getBootstrap().getConfiguration().setPath("config/orion.xml");
        GitRepositories backend = repositoryWith(
                configuration, Map.of("material.p12", materialBytes(configuration)));
        assertBootstrapFailure(() -> {
            try (BootstrapContext ignored = openContext(configuration, ENVIRONMENT, backend, true)) {
                // Successful bootstrap must fail the assertion, while still closing its resources.
            }
        });
    }

    @Test
    void rejectsUnsupportedDirectConfigurationBackendBeforeRuntimeConstruction() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setLocation("https://config.example/orion");

        assertBootstrapFailure(() -> openContext(
                configuration,
                ENVIRONMENT,
                GitStorage.inMemory(testRuntime.unstartedEvents())));
    }

    @Test
    void rejectsWrongMaterialPasswordBeforeRuntimeConstruction() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of(
                        "orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)));

        assertBootstrapFailure(() -> openContext(
                configuration,
                Map.of(PASSWORD_ENV, "wrong-password"),
                backend));
    }

    @Test
    void opensAndReloadsExistingDirectMaterialFromItsExactLocationReference() throws Exception {
        BootstrapConfiguration configuration = configuration();
        try (GitRepositories backend = repositoryWith(
                configuration,
                Map.of("orion.xml", bytes("configuration")))) {
            Path materialPath = tempDir.resolve("existing-material.p12");
            Files.write(materialPath, materialBytes(configuration));
            makeOwnerOnly(materialPath);
            configuration.getBootstrap().getKeyMaterial().setLocation("env:ORION_TEST_MATERIAL_LOCATION");
            Map<String, String> environment = Map.of(
                    PASSWORD_ENV, "correct-password",
                    "ORION_TEST_MATERIAL_LOCATION", materialPath.toString());

            String activeKeyId;
            try (BootstrapContext context = openContext(configuration, environment, borrow(backend))) {
                activeKeyId = context.keyMaterial().signingKey().alias();
            }
            try (BootstrapContext context = openContext(configuration, environment, borrow(backend))) {
                assertThat(context.keyMaterial().signingKey().alias()).isEqualTo(activeKeyId);
            }
        }
    }

    @Test
    void rejectsInsecureDirectFileMaterialWithoutDisclosingItsPath() throws Exception {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(
                configuration,
                Map.of("orion.xml", bytes("configuration")));
        Path materialPath = tempDir.toRealPath().resolve("insecure-material.p12");
        Files.write(materialPath, materialBytes(configuration));
        Files.setPosixFilePermissions(materialPath, PosixFilePermissions.fromString("rw-r--r--"));
        configuration.getBootstrap().getKeyMaterial().setLocation(materialPath.toString());

        assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, backend))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap inputs are unavailable or invalid")
                .hasMessageNotContaining(materialPath.toString());
    }

    private static void makeOwnerOnly(Path path) throws Exception {
        if (Files.getFileStore(path).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void closesBootstrapSubscriptionsWithTheContext() {
        Map<Class<?>, Integer> subscriptions = new LinkedHashMap<>();
        OrionEventManager events = new OrionEventManager() {
            @Override
            public <T extends OrionEvent> Subscription subscribe(Class<T> type, Consumer<? super T> handler) {
                Subscription registered = super.subscribe(type, handler);
                subscriptions.merge(type, 1, Integer::sum);
                return () -> {
                    registered.close();
                    subscriptions.compute(type, (key, count) -> count == 1 ? null : count - 1);
                };
            }
        };
        try (BootstrapContext context = BootstrapContext.open(
                configuration(), ENVIRONMENT, true, events)) {
            assertThat(context.configurationStorage()).isSameAs(context.configurationStorage());
            assertThat(subscriptions).isNotEmpty();
            Map<Class<?>, Integer> before = Map.copyOf(subscriptions);
            BootstrapConfiguration next = configuration();
            next.getBootstrap().getKeyMaterial().getServerSigning()
                    .setActive(new SigningKeyReferenceConfig("server-signing-v2", 1));
            assertThatThrownBy(() -> BootstrapContext.open(next, ENVIRONMENT, true, events))
                    .rootCause().hasMessageContaining("server-signing-v2");
            assertThat(subscriptions).isEqualTo(before);
        }
        assertThat(subscriptions).isEmpty();
    }

    @Test
    void keepsBootstrapRevisionUnchangedAcrossRestart() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("shared-configuration", Map.of("orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        String location = "git+" + upstream.bare().toUri();
        configuration.getBootstrap().getConfiguration().setLocation(location);
        configuration.getBootstrap().getKeyMaterial().setLocation(location);
        try (Git ignored = upstream.git()) {
            OrionDocumentRevision original;
            try (BootstrapContext first = openContext(configuration, ENVIRONMENT)) {
                original = first.configurationStorage().load();
                assertThat(original.result().valueOrFailure("configuration").system().proxies()).isEmpty();
            }
            try (BootstrapContext restarted = openContext(configuration, ENVIRONMENT)) {
                assertThat(restarted.configurationStorage().load()).isEqualTo(original);
                String cache = restarted.repositoryProvider()
                        .find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("config").repositoryId().name();
                assertThat(restarted.repositoryProvider().isPublicRepositoryName(cache)).isFalse();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acceptsXmlAndItsNewIdentityFromOneCommitInEitherSubscriptionOrder(boolean xmlFirst)
            throws Exception {
        char[] password = ENVIRONMENT.get(PASSWORD_ENV).toCharArray();
        InMemoryBlobStorage staged = testRuntime.pkcs12Store(password);
        byte[] initial = staged.readBytes(new VcRevision.Latest());
        KeyMaterialId identity = new KeyMaterialId("identity", 1);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(password);
             OrionKeyMaterial writer = OrionKeyMaterial.open(new KeyMaterialRepository(
                     staged, new KeyMaterialCodec(options), testRuntime.events()));
             KeyMaterialOperation edit = writer.open(new VcRevision.Stored(writer.revision()))) {
            edit.material(identity.alias(), Set.of(KeyMaterialPurpose.TLS_IDENTITY),
                    KeyMaterialAlgorithm.RSA).generate(2048);
            edit.commit(VcChangeDescription.EMPTY);
        }
        OrionHttpsConfiguration https = new OrionHttpsConfiguration(false, "localhost", 8443, null,
                Optional.of(identity), Optional.empty(), OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                List.of(), Optional.empty());
        OrionDocument updated = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                Optional.of(https), List.of(), List.of(), List.of(), List.of(), List.of()), List.of());
        ByteArrayOutputStream xml = new ByteArrayOutputStream();
        OrionDocumentCodec.write(updated, xml);

        GitRepositories provider = repositoryWith(configuration(),
                Map.of("orion.xml", xml(), "material.p12", initial));
        testRuntime.own(provider);
        testRuntime.awaitEvents();
        GitRef branch = orion(provider).ref("main");
        GitFile config = branch.file("orion.xml");
        GitFile keys = branch.file("material.p12");
        GitBlobStorage first = new GitBlobStorage(xmlFirst ? config : keys);
        GitBlobStorage second = new GitBlobStorage(xmlFirst ? keys : config);
        OrionEventManager events = testRuntime.events();
        try (BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(xmlFirst ? first : second, events);
             KeyMaterialOptions options = KeyMaterialOptions.pkcs12(ENVIRONMENT.get(PASSWORD_ENV).toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     xmlFirst ? second : first, new KeyMaterialCodec(options), events))) {
            OrionConfigurationEditor editor = new OrionConfigurationEditor(storage, material, events);
            editor.onStart();
            List<OrionEvent> delivered = new ArrayList<>();
            try (Subscription blobs = events.subscribe(VcResourceModified.class, delivered::add);
                 Subscription documents = events.subscribe(ConfigurationChanged.class, delivered::add);
                 GitFileAccess files = branch.open()) {
                files.entry("orion.xml").write(xml.toByteArray());
                files.entry("material.p12").write(staged.readBytes(new VcRevision.Latest()));
                VcRevision.Stored next = files.commit(VcChangeDescription.EMPTY);
                branch.update(files.baseRevision(), next);
                testRuntime.awaitEvents();

                assertThat(delivered).hasSize(3);
                assertThat(delivered.subList(0, 2)).allSatisfy(event -> {
                    assertThat(event).isInstanceOfSatisfying(VcResourceModified.class, change -> {
                        assertThat(change.oldRevision()).isEqualTo(files.baseRevision());
                        assertThat(change.revision()).isEqualTo(next);
                    });
                });
                assertThat(delivered.subList(0, 2)).extracting(event -> ((VcResourceModified) event).resourceId())
                        .containsExactlyInAnyOrder(first.id(), second.id());
                assertThat(delivered.get(2)).isInstanceOf(ConfigurationChanged.class);
                assertThat(editor.current().revision()).isEqualTo(next);
                assertThat(editor.current().result().valueOrFailure("configuration").system().https()
                        .orElseThrow().identity()).contains(identity);
            } finally {
                editor.onStop();
            }
        }
    }

    private static NativeGitRepository orion(GitRepositories repositories) {
        return repositories.find("orion").valueOrFailure("orion");
    }

    private static GitBlobStorage materialStorage(GitRepositories provider) {
        return new GitBlobStorage(orion(provider).ref("main").file("material.p12"));
    }

    private static VcRevision materialRevision(GitRepositories provider) {
        try (GitBlobStorage storage = materialStorage(provider)) {
            return storage.read(new VcRevision.Latest(), operation -> operation.revision());
        }
    }

    private static byte[] xml() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(new AccessControl()), output);
        return output.toByteArray();
    }

    @Test
    void runtimeActivatesBootstrapWithoutCreatingAProxyAlias() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("runtime-activation", Map.of("orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        configuration.getBootstrap().getKeyMaterial().setLocation("git+" + upstream.bare().toUri());
        try (var ignored = upstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT)) {
            var component = runtimeComponent(configuration, context, false);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication())
                        .isEqualTo(RUNNING);
                OrionVersionedConfigurationStorage storage = context.configurationStorage();
                var snapshot = storage.load();
                assertThat(snapshot.result().valueOrFailure("Cannot read configuration document")
                        .system().proxies()).isEmpty();
                assertThat(context.repositoryProvider().isPublicRepositoryName("proxy/system/material")).isFalse();
            } finally {
                lifecycle.shutdownApplication();
                testRuntime.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid-xml", "missing-primary", "deleted-ref"})
    void rejectsInvalidHeadAtStartupWhenDefaultCreationIsDisabled(String change) throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(configuration, Map.of(
                "orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        NativeGitRepository repository = backend.find("orion").valueOrFailure("configuration repository");

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            OrionComponent component = runtimeComponent(configuration, context, false);
            String approvedCommit = repository.refs().get("refs/heads/main");
            switch (change) {
                case "invalid-xml" ->
                        {
                    FileTestSupport.initialize(repository, "refs/heads/main");
                    try (GitFileAccess fileAccess =
                            repository.ref("refs/heads/main").open()) {
                        fileAccess.entry("orion.xml").write(bytes("<not-valid-xml"));
                        VcRevision.Stored commit = fileAccess.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY,
                                        "invalid update after bootstrap input load"));
                        repository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
                    }
        }
                case "missing-primary" ->
                        {
                    FileTestSupport.initialize(repository, "refs/heads/main");
                    try (GitFileAccess fileAccess =
                            repository.ref("refs/heads/main").open()) {
                        fileAccess.entry("orion.xml").delete();
                        VcRevision.Stored commit = fileAccess.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY,
                                        "remove primary configuration after bootstrap input load"));
                        repository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
                    }
        }
                case "deleted-ref" -> assertThat(repository.updateRefs(List.of(RefUpdate.fromWire(
                        "refs/heads/main", repository.refs().get("refs/heads/main"), "0".repeat(40))), true))
                        .extracting(RefUpdateResult::status).containsExactly(RefUpdateResult.Status.APPLIED);
                default -> throw new AssertionError(change);
            }
            String invalidCommit = repository.refs().get("refs/heads/main");
            assertThat(invalidCommit).isNotEqualTo(approvedCommit);

            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication()).isEqualTo(ERR);
                assertThat(component.orionAccessControlService().isRunning()).isFalse();
                assertThat(repository.refs().get("refs/heads/main")).isEqualTo(invalidCommit);
            } finally {
                lifecycle.shutdownApplication();
                testRuntime.close();
            }
        }
    }

    @Test
    void catchesUpToAValidConfigurationCommitAfterThePinnedBootstrapRead() throws Exception {
        BootstrapConfiguration configuration = configuration();
        GitRepositories backend = repositoryWith(configuration, Map.of(
                "orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        NativeGitRepository repository = backend.find("orion").valueOrFailure("configuration repository");

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            AccessControl acl = new AccessControl(List.of(new User(
                    "later-user", null, null, "later@example.test", List.of(), List.of(), List.of())),
                    List.of(), List.of());
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            OrionDocumentCodec.write(OrionDocument.withAccessControl(acl), output);
            FileTestSupport.initialize(repository, "refs/heads/main");
            try (GitFileAccess fileAccess =
                    repository.ref("refs/heads/main").open()) {
                fileAccess.entry("orion.xml").write(output.toByteArray());
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(
                                VcChangeAuthor.EMPTY,
                                "valid update after bootstrap input load"));
                repository.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
            }

            OrionComponent component = runtimeComponent(configuration, context, false);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                assertThat(component.orionAccessControlService().userExists("later-user")).isTrue();
            } finally {
                lifecycle.shutdownApplication();
                testRuntime.close();
            }
        }
    }

    @Test
    void retainsLastValidRemoteConfigurationThroughInvalidUpdateAndActivatesLaterRevision() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream unrelatedUpstream = upstream("unrelated-proxy", Map.of("README", bytes("unrelated")));
        GitProxyBinding unrelated = new GitProxyBinding(new RemoteAlias("unrelated"),
                new GitProxyBinding.Direct(unrelatedUpstream.bare().toUri(), GitCredentialKind.NONE,
                        Optional.empty(), Optional.empty()), "main");
        OrionDocument first = new OrionDocument(new OrionDocument.SystemConfiguration(
                new AccessControl(), Optional.empty(), List.of(), List.of(unrelated), List.of(),
                List.of(), List.of()), List.of());
        ByteArrayOutputStream firstXml = new ByteArrayOutputStream();
        OrionDocumentCodec.write(first, firstXml);
        Upstream upstream = upstream("deferred-bootstrap", Map.of(
                "orion.xml", firstXml.toByteArray(), "material.p12", materialBytes(configuration)));
        String location = "git+" + upstream.bare().toUri();
        configuration.getBootstrap().getConfiguration().setLocation(location);
        configuration.getBootstrap().getKeyMaterial().setLocation(location);
        GitStorage backend = GitStorage.inMemory(testRuntime.unstartedEvents());

        try (Git ignored = upstream.git();
             Git ignoredUnrelated = unrelatedUpstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            String cache = context.repositoryProvider()
                    .find(RepositoryName.BOOTSTRAP_CONFIG).valueOrFailure("config").repositoryId().name();
            NativeGitRepository source = context.repositoryProvider().find("bootstrap-config")
                    .valueOrFailure("remote configuration source");
            OrionComponent component = runtimeComponent(configuration, context, false);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                FileTestSupport.initialize(source, "refs/heads/main");
                try (GitFileAccess fileAccess =
                        source.ref("refs/heads/main").open()) {
                    fileAccess.entry("orion.xml").write(bytes("<not-valid-xml"));
                    VcRevision.Stored commit = fileAccess.commit(
                            new VcChangeDescription(
                                    VcChangeAuthor.EMPTY, "invalid B after activating A"));
                    source.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
                }

                String invalidB = source.refs().get("refs/heads/main");

                testRuntime.awaitEvents();
                assertThat(component.configurationEditor().current().result()
                        .valueOrFailure("Cannot read configuration document")).isEqualTo(first);
                assertThat(source.refs().get("refs/heads/main")).isEqualTo(invalidB);
                assertThat(context.repositoryProvider().isPublicRepositoryName(cache)).isFalse();

                assertThat(context.repositoryProvider().find(unrelated.publicRepositoryName()).isFailure()).isFalse();
                assertThat(source.refs().get("refs/heads/main")).isEqualTo(invalidB);

                AccessControl acl = new AccessControl(List.of(new User(
                        "later-user", null, null, "later@example.test", List.of(), List.of(), List.of())),
                        List.of(), List.of());
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                OrionDocument valid = new OrionDocument(new OrionDocument.SystemConfiguration(
                        acl, Optional.empty(), List.of(), List.of(unrelated), List.of(),
                        List.of(), List.of()), List.of());
                OrionDocumentCodec.write(valid, output);
                FileTestSupport.initialize(source, "refs/heads/main");
                try (GitFileAccess fileAccess =
                        source.ref("refs/heads/main").open()) {
                    fileAccess.entry("orion.xml").write(output.toByteArray());
                    VcRevision.Stored commit = fileAccess.commit(
                            new VcChangeDescription(
                                    VcChangeAuthor.EMPTY, "valid C after invalid B"));
                    source.ref("refs/heads/main").update(fileAccess.baseRevision(), commit);
                }

                String validC = source.refs().get("refs/heads/main");
                assertThat(validC).isNotEqualTo(invalidB);
                testRuntime.awaitEvents();
                assertThat(component.orionAccessControlService().userExists("later-user")).isTrue();
                assertThat(source.refs().get("refs/heads/main")).isEqualTo(validC);
            } finally {
                lifecycle.shutdownApplication();
                testRuntime.close();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void runtimeKeepsAnExternalConfigurationRepositoryUsable(boolean remoteMaterial) throws Exception {
        BootstrapConfiguration configuration = configuration();
        Path directory = tempDir.resolve("plain-configuration");
        Files.createDirectories(directory);
        seedExternalConfiguration(directory, xml());
        configuration.getBootstrap().getConfiguration().setLocation(directory.toString());
        if (!remoteMaterial) seedMaterial(configuration);
        Upstream upstream = remoteMaterial
                ? upstream("remote-material", Map.of("material.p12", materialBytes(configuration))) : null;
        if (upstream != null) {
            configuration.getBootstrap().getKeyMaterial().setLocation("git+" + upstream.bare().toUri());
        }
        try (var ignored = upstream == null ? null : upstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT, true)) {
            VcRevision before = context.configurationStorage().load().revision();
            var component = runtimeComponent(configuration, context, true);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication())
                        .isEqualTo(RUNNING);
                OrionVersionedConfigurationStorage local = context.configurationStorage();
                OrionDocumentRevision loaded = local.load();
                assertThat(loaded.result().valueOrFailure("configuration").system().proxies()).isEmpty();
                assertThat(loaded.revision()).isEqualTo(before);
                assertThat(context.repositoryProvider().isPublicRepositoryName("proxy/system/material")).isFalse();
            } finally {
                lifecycle.shutdownApplication();
                testRuntime.close();
            }
        }
    }

    @Test
    void invalidStoredSecretStopsStartupBeforeAgentAndPublicTransports() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Path directory = tempDir.resolve("invalid-configuration");
        Files.createDirectories(directory);
        OrionDocument invalid = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                Optional.empty(), List.of(new ConfigurationSecret("bad", "invalid")),
                List.of(), List.of(),
                List.of(), List.of()), List.of());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OrionDocumentCodec.write(invalid, output);
        seedExternalConfiguration(directory, output.toByteArray());
        configuration.getBootstrap().getConfiguration().setLocation(directory.toString());
        seedMaterial(configuration);
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, true)) {
            var component = runtimeComponent(configuration, context, true);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication())
                        .isEqualTo(ERR);
                for (String name : List.of("agent-session-server", "transports")) {
                    assertThat(component.runtimeStateMachine().childStatuses().get(name).state())
                            .isEqualTo(NEW);
                }
            } finally {
                lifecycle.shutdownApplication();
                testRuntime.close();
            }
        }
    }

    private static void seedExternalConfiguration(Path directory, byte[] content) throws Exception {
        Path worktree = directory.resolveSibling(directory.getFileName() + "-seed");
        try (Git git = Git.init().setDirectory(worktree.toFile()).setInitialBranch("main").call()) {
            Files.write(worktree.resolve("orion.xml"), content);
            git.add().addFilepattern("orion.xml").call();
            git.commit().setMessage("initial configuration").setAuthor("Test", "test@example.test").call();
            try (Git bare = Git.cloneRepository().setURI(worktree.toUri().toString())
                    .setDirectory(directory.toFile()).setBare(true).call()) {
                assertThat(bare.getRepository().isBare()).isTrue();
            }
        }
    }

    private OrionComponent runtimeComponent(
            BootstrapConfiguration configuration, BootstrapContext context, boolean createIfMissing)
            throws Exception {
        return DaggerOrionComponent.builder()
                .bootstrapConfiguration(configuration)
                .createIfMissing(createIfMissing)
                .configurationStorage(context.configurationStorage())
                .rootPasswordReset(new RootPasswordReset(false))
                .keyMaterial(context.keyMaterial())
                .eventManager(testRuntime.unstartedEvents())
                .gitRepositoryFactory(context.gitRepositoryFactory())
                .gitRepositories(context.repositoryProvider())
                .s3Transport(context.s3Transport())
                .build();
    }

    private BootstrapConfiguration configuration() {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getBootstrap().setBaseDir(tempDir.toString());
        configuration.getStorage().setLocation(tempDir.resolve("repositories").toUri().toString());
        configuration.getBootstrap().getKeyMaterial().setPassword("env:" + PASSWORD_ENV);
        configuration.getTransport().getGit().setEnabled(false);
        configuration.getTransport().getSsh().setEnabled(false);
        configuration.getTransport().getHttp().setEnabled(false);
        return configuration;
    }

    private GitRepositories repositoryWith(
            BootstrapConfiguration configuration,
            Map<String, byte[]> files) throws Exception {
        GitRepositories backend = new GitRepositories();
        NativeGitRepository repository = memory.create(RepositoryName.parse("orion"))
                .valueOrFailure("create repository");
        testRuntime.own(repository);
        backend.register("orion", repository);
        String branch = configuration.getBootstrap().getConfiguration().selectedRef();
        FileTestSupport.initialize(repository, branch);
        try (GitFileAccess fileAccess = repository.ref(branch).open()) {
            for (Map.Entry<String, byte[]> fileEntry : files.entrySet()) {
                fileAccess.entry(fileEntry.getKey()).write(fileEntry.getValue());
            }
            VcRevision.Stored commit = fileAccess.commit(
                    new VcChangeDescription(
                            VcChangeAuthor.EMPTY, "seed bootstrap inputs"));
            repository.ref(branch).update(fileAccess.baseRevision(), commit);
        }

        return backend;
    }



    private byte[] materialBytes(BootstrapConfiguration configuration) throws Exception {
        return materialBytes(configuration, List.of());
    }

    private byte[] materialBytes(BootstrapConfiguration configuration,
            List<KeyMaterialId> descriptors) throws Exception {
        try (pro.deta.orion.test.util.OrionTestRuntime fixtureRuntime =
                     new pro.deta.orion.test.util.OrionTestRuntime()) {
            InMemoryBlobStorage store = fixtureRuntime.pkcs12Store(ENVIRONMENT.get(PASSWORD_ENV).toCharArray());
            try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(
                    ENVIRONMENT.get(PASSWORD_ENV).toCharArray());
                 OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                         store, new KeyMaterialCodec(options), fixtureRuntime.events()))) {
                try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                    modification.material(KeyMaterialBootstrap.signingKeys(
                            configuration.getBootstrap().getKeyMaterial()).getFirst().alias(),
                            Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA).generate(2048);
                    for (KeyMaterialId descriptor : descriptors) {
                        modification.material(descriptor.alias(), Set.of(KeyMaterialPurpose.SSH_HOST),
                                KeyMaterialAlgorithm.RSA).generate(2048);
                    }
                    modification.commit(VcChangeDescription.EMPTY);
                }
            }
            return store.readBytes(new VcRevision.Latest());
        }
    }

    private void seedMaterial(BootstrapConfiguration configuration) throws Exception {
        try (GitStorage storage = GitStorage.file(
                new ConfigurationContext(configuration).getFileGitStoragePath(), testRuntime.unstartedEvents());
             NativeGitRepository repository = storage.create(RepositoryName.parse("orion"))
                     .valueOrFailure("material repository")) {
            String branch = configuration.getBootstrap().getKeyMaterial().selectedRef();
            FileTestSupport.initialize(repository, branch);
            try (GitFileAccess operation = repository.ref(branch).open()) {
                operation.entry("material.p12").write(materialBytes(configuration));
                VcRevision.Stored commit = operation.commit(VcChangeDescription.EMPTY);
                repository.ref(branch).update(operation.baseRevision(), commit);
            }
        }
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private Upstream upstream(String name, Map<String, byte[]> files) throws Exception {
        Path worktree = tempDir.resolve(name + "-worktree");
        Path bare = tempDir.resolve(name + "-remote.git");
        Git git = Git.init().setDirectory(worktree.toFile()).setInitialBranch("main").call();
        for (Map.Entry<String, byte[]> entry : files.entrySet()) {
            Files.write(worktree.resolve(entry.getKey()), entry.getValue());
        }
        git.add().addFilepattern(".").call();
        git.commit().setMessage("bootstrap inputs").setAuthor("Test", "test@example.invalid").call();
        try (Git ignored = Git.cloneRepository()
                .setURI(worktree.toUri().toString())
                .setDirectory(bare.toFile())
                .setBare(true)
                .call()) {
            // Bare fixture is ready.
        }
        return new Upstream(git, bare);
    }

    private static void assertBootstrapFailure(ThrowingOpen open) {
        assertThatThrownBy(open::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Bootstrap inputs are unavailable or invalid");
    }

    @FunctionalInterface
    private interface ThrowingOpen {
        void run() throws Exception;
    }

    private record Upstream(Git git, Path bare) {
    }
}
