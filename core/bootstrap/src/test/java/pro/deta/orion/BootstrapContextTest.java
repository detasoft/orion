package pro.deta.orion;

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

import pro.deta.orion.git.fileapi.GitFileEvents;

import org.apache.sshd.common.keyprovider.KeyPairProvider;
import java.util.ArrayList;
import java.security.KeyPair;
import java.security.GeneralSecurityException;
import java.util.Set;

import pro.deta.orion.util.*;

import pro.deta.orion.config.OrionConfigurationEditor;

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
import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.git.s3.S3NativeGitRepositoryFactory;
import pro.deta.orion.git.s3.S3Transport;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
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

import java.io.IOException;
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

    private pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend borrow(
            NativeGitRepositoryProvider owner) {
        return backend(owner, false);
    }

    private pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend backend(
            NativeGitRepositoryProvider owner, boolean closeOwner) {
        return new pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend() {
            @Override
            public void close() {
                if (closeOwner) owner.close();
            }

            @Override
            public List<String> repositoryNames() {
                return owner.repositoryNames();
            }

            @Override
            public boolean exists(pro.deta.orion.schema.orion.v2.RepositoryName name) {
                return owner.exists(name.value());
            }

            @Override
            public Result<NativeGitRepository> open(pro.deta.orion.schema.orion.v2.RepositoryName name) {
                return borrowed(owner.find(name.value()));
            }

            @Override
            public Result<NativeGitRepository> create(pro.deta.orion.schema.orion.v2.RepositoryName name) {
                return borrowed(owner.create(name.value()));
            }
        };
    }

    private Result<NativeGitRepository> borrowed(Result<NativeGitRepository> result) {
        if (result instanceof Result.Success<NativeGitRepository> success) {
            NativeGitRepository repository = success.value();
            return new Result.Success<>(new NativeGitRepository(repository.name(), repository.storage(),
                    repository.index(), testRuntime.unstartedEvents()) {
                @Override
                public void close() {
                }
            });
        }
        return result;
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment) {
        return BootstrapContext.open(configuration, environment, testRuntime.unstartedEvents());
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            boolean createIfMissing) {
        return BootstrapContext.open(
                configuration,
                environment,
                new KeyMaterialCreation(createIfMissing),
                testRuntime.unstartedEvents());
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            NativeGitRepositoryProvider owner) {
        return BootstrapContext.open(configuration, environment, backend(owner, true), testRuntime.unstartedEvents());
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            NativeGitRepositoryProvider owner, boolean createIfMissing) {
        return BootstrapContext.open(configuration, environment, backend(owner, true),
                new KeyMaterialCreation(createIfMissing), testRuntime.unstartedEvents());
    }

    private BootstrapContext openContext(BootstrapConfiguration configuration, Map<String, String> environment,
            pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend backing) {
        return BootstrapContext.open(configuration, environment, backing, testRuntime.unstartedEvents());
    }

    @Test
    void componentExposesTheSameS3TransportUsedByConfiguredRepositories() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(configuration, Map.of(
                "orion.xml", xml(), "material.p12", materialBytes(configuration)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            OrionComponent component = runtimeComponent(configuration, context);
            assertThat(component.s3Transport()).isSameAs(context.s3Transport());
            context.storageFactory().repositoryNames();
            component.s3Transport().close();
            assertThatThrownBy(() -> context.storageFactory().repositoryNames())
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
        }
    }

    @Test
    void opensConfigurationAndMaterialFromOneLocalRepository() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(
                configuration,
                Map.of(
                        "orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)));
        String initialRevision = backend.find("orion").valueOrFailure("configuration repository")
                .refs().get("refs/heads/main");

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            String configurationRepository = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE)
                    .orElseThrow();
            String materialRepository = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.MATERIAL_SOURCE)
                    .orElseThrow();

            assertThat(configurationRepository).isEqualTo("orion");
            assertThat(materialRepository).isEqualTo(configurationRepository);
            assertThat(context.repositoryProvider().repositoryNames()).containsExactly("orion");
            assertThat(context.repositoryProvider().find(configurationRepository)
                    .valueOrFailure("configuration repository").refs().get("refs/heads/main"))
                    .isEqualTo(initialRevision);
            assertThat(context.signingMaterial().active().alias()).isNotBlank();
            assertThat(context.keyMaterial().contains(context.signingMaterial().active())).isTrue();
            context.sshHostKeys(List.of());

        }
        assertThatThrownBy(() -> backend.find("orion")).hasMessageContaining("closed");
    }

    @ParameterizedTest
    @ValueSource(strings = {"configuration", "material"})
    void pinnedConfigurationReadsRemainIndependentOfLaterBootstrapSourceUpdates(String delayedInput)
            throws Exception {
        BootstrapConfiguration configuration = configuration();
        OrionDocument first = OrionDocument.withAccessControl(new AccessControl());
        NativeGitRepositoryProvider backend = repositoryWith(configuration, Map.of(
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
                    repository.files().open(repository.index().resolve(repository.ref("refs/heads/main")))) {
                access.write(
                        "configuration".equals(delayedInput) ? "orion.xml" : "material.p12",
                        "configuration".equals(delayedInput)
                                ? output.toByteArray()
                                : bytes("replaced material"));
                repository.refUpdate(
                        repository.ref("refs/heads/main"),
                        access.revision(),
                        access.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY, "advance bootstrap source")));
            }

            try (BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(new GitBlobStorage(
                    context.repositoryFactory().fileEvents(NativeGitRepositoryFactory.CONFIGURATION_SOURCE,
                            configuration.getBootstrap().getConfiguration())), testRuntime.unstartedEvents())) {
                assertThat(
                                storage.load(new VcRevision.Stored(firstCommit))
                                        .result()
                                                .valueOrFailure("Cannot read configuration document")).isEqualTo(first);
                assertThat(storage.load().result().valueOrFailure("Cannot read configuration document"))
                        .isEqualTo("configuration".equals(delayedInput) ? updated : first);
            }
            byte[] payload = bytes("already loaded material");
            assertThat(context.keyMaterial().verify(context.signingMaterial().active(), payload,
                    context.keyMaterial().sign(context.signingMaterial().active(), payload))).isTrue();
        }
    }

    @Test
    void reloadsDefaultSshHostKeysWithoutReplacingThem() throws Exception {
        BootstrapConfiguration configuration = configuration();
        List<byte[]> publicKeys = new ArrayList<>();
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, true)) {
            for (KeyPair pair : context.sshHostKeys(List.of()).loadKeys(null)) {
                publicKeys.add(pair.getPublic().getEncoded());
            }
        }
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT)) {
            assertThat(context.sshHostKeys(List.of()).loadKeys(null))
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
        NativeGitRepositoryProvider backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", materialBytes(configuration, stored)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, borrow(backend))) {
            byte[] latestPublic = context.keyMaterial().read(latest).publicKey().getEncoded();
            byte[] firstPublic = context.keyMaterial().read(first).publicKey().getEncoded();
            assertThat(context.sshHostKeys(List.of(latest.alias())).loadKeys(null))
                    .extracting(pair -> pair.getPublic().getEncoded()).containsExactly(latestPublic);
            assertThatThrownBy(() -> context.sshHostKeys(List.of("node-a-rsa")))
                    .isInstanceOf(GeneralSecurityException.class);
            assertThat(context.sshHostKeys(List.of("node-a-rsa-v1")).loadKeys(null))
                    .extracting(pair -> pair.getPublic().getEncoded()).containsExactly(firstPublic);
            KeyPairProvider provider = context.sshHostKeys(
                    List.of(latest.alias(), first.alias()));
            assertThat(provider.loadKey(null, KeyPairProvider.SSH_RSA)
                    .getPublic().getEncoded()).isEqualTo(latestPublic);
            assertThat(context.sshHostKeys(List.of()).loadKeys(null)).hasSize(3);

            assertThatThrownBy(() -> context.sshHostKeys(List.of("missing")))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("missing");
        }
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThat(context.sshHostKeys(List.of()).loadKeys(null)).hasSize(3);
        }
    }

    @Test
    void doesNotResolveAMissingConcreteSshAliasAsALogicalAlias() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12",
                        materialBytes(configuration, List.of(new KeyMaterialId("node-a-rsa-v1-v3", 1)))));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThatThrownBy(() -> context.sshHostKeys(List.of("node-a-rsa-v1")))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("node-a-rsa-v1");
        }
    }

    @Test
    void existingSshProviderStopsReturningDeletedMaterial() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", materialBytes(configuration)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend, true)) {
            context.sshHostKeys(List.of());
            KeyPairProvider provider = context.sshHostKeys(List.of("ssh-host-ec-v1"));
            assertThat(provider.loadKeys(null)).hasSize(1);
            KeyMaterialId removed = context.keyMaterial().read(
                    new pro.deta.orion.keymaterial.KeyMaterialId("ssh-host-ec-v1", 1)).id();
            try (KeyMaterialOperation modification =
                    context.keyMaterial()
                            .open(new VcRevision.Stored(context.keyMaterial().revision()))) {
                modification.delete(removed);
                modification.commit(VcChangeDescription.EMPTY);
            }
            assertThatThrownBy(() -> provider.loadKeys(null)).isInstanceOf(GeneralSecurityException.class);
        }
    }

    @Test
    void publishesDefaultSshHostKeysAsOneMaterialRevision() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(configuration,
                Map.of("orion.xml", xml(), "material.p12", materialBytes(configuration)));
        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            String before = context.keyMaterial().revision();
            context.sshHostKeys(List.of());
            String saved = context.keyMaterial().revision();
            assertThat(saved).isEqualTo(backend.retained("orion").refs().get("refs/heads/main"))
                    .isNotEqualTo(before);
            context.sshHostKeys(List.of());
            assertThat(context.keyMaterial().revision()).isEqualTo(saved);
        }
    }

    @Test
    void rejectsAnUnresolvedExplicitSshHostKeyWhenSelectingHostKeys() throws Exception {
        BootstrapConfiguration configuration = configuration();
        SshHostKeyReferenceConfig reference = new SshHostKeyReferenceConfig();
        reference.setAlias("missing-ssh-host-key");
        configuration.getTransport().getSsh().setHostKeys(List.of(reference));
        NativeGitRepositoryProvider backend = repositoryWith(
                configuration,
                Map.of(
                        "orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)));

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            assertThatThrownBy(() -> context.sshHostKeys(List.of(
                    reference.getAlias())))
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("missing-ssh-host-key");
        }
        assertThatThrownBy(() -> backend.find("orion")).hasMessageContaining("closed");
    }

    @Test
    void keepsExistingRuntimeWhenConfigurationReferencesUnstagedSigningMaterial() throws Exception {
        BootstrapConfiguration initial = configuration();
        try (NativeGitRepositoryProvider backend = repositoryWith(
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
                oldSignature = current.keyMaterial().sign(current.signingMaterial().active(), payload);
                assertThatThrownBy(() -> openContext(next, ENVIRONMENT, borrow(backend)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Bootstrap inputs are unavailable or invalid")
                        .rootCause()
                        .hasMessageContaining("server-signing-v2");
                assertThat(current.keyMaterial().verify(current.signingMaterial().active(),
                        payload, oldSignature)).isTrue();

                KeyMaterialId staged = new KeyMaterialId("server-signing-v2", 1);
                try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("correct-password".toCharArray());
                     OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                             new GitBlobStorage(new GitFileEvents(
                                     new GitFile(
                                         backend,
                                         "orion",
                                         "refs/heads/main",
                                         "material.p12"))),
                             new KeyMaterialCodec(options),
                             testRuntime.unstartedEvents()))) {
                    try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                        modification.generateKey("server-signing-v2", Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                                KeyMaterialAlgorithm.RSA, 2048);
                        modification.commit(VcChangeDescription.EMPTY);
                    }
                }

                try (BootstrapContext activated = openContext(next, ENVIRONMENT, borrow(backend))) {
                    assertThat(activated.signingMaterial().active().alias())
                            .isEqualTo("server-signing-v2");
                    assertThat(activated.keyMaterial().verify(activated.signingMaterial().verification().getFirst(),
                            payload, oldSignature)).isTrue();
                }
            }

            try (BootstrapContext restored = openContext(initial, ENVIRONMENT, borrow(backend))) {
                assertThat(restored.signingMaterial().active().alias()).isEqualTo("server-signing-v1");
                assertThat(restored.keyMaterial().verify(restored.signingMaterial().active(),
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
        try (NativeGitRepositoryProvider backend = repositoryWith(
                configuration, Map.of("orion.xml", bytes("configuration")))) {
            assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(backend)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Bootstrap inputs are unavailable or invalid")
                    .rootCause()
                    .hasMessageContaining("Bootstrap source path is unavailable: material");
            VcRevision materialRevision = new GitBlobStorage(new GitFileEvents(
                    new GitFile(
                        backend,
                        "orion",
                        "refs/heads/main",
                        "material.p12"))).read(new VcRevision.Latest(), operation -> operation.revision());
            assertThat(materialRevision)
                    .isEqualTo(backend.retained("orion").index().resolve(new VcRevision.Ref("refs/heads/main")));
        }
    }

    @Test
    void restoresPinnedConfigurationAndMaterialBytesWithoutChangingSigningIdentity() throws Exception {
        BootstrapConfiguration configuration = configuration();
        try (NativeGitRepositoryProvider source = repositoryWith(
                configuration,
                Map.of("orion.xml", bytes("configuration"),
                        "material.p12", materialBytes(configuration)))) {
            byte[] payload = bytes("restored-identity");
            byte[] signature;
            try (BootstrapContext original = openContext(configuration, ENVIRONMENT, borrow(source))) {
                signature = original.keyMaterial().sign(original.signingMaterial().active(), payload);
            }
            NativeGitRepository savedRepository = source.find("orion").valueOrFailure("repository");
            Map<String, byte[]> backup =
                    Map.of(
                            "orion.xml",
                            savedRepository
                                    .files()
                                    .read(
                                            savedRepository.index().resolve(savedRepository.ref("refs/heads/main")),
                                            file -> file.readBytes("orion.xml")),
                            "material.p12",
                            savedRepository
                                    .files()
                                    .read(
                                            savedRepository.index().resolve(savedRepository.ref("refs/heads/main")),
                                            file -> file.readBytes("material.p12")));
            assertThat(source.find("orion").valueOrFailure("repository").refs()).containsKey("refs/heads/main");

            try (NativeGitRepositoryProvider incomplete = repositoryWith(
                    configuration, Map.of("orion.xml", backup.get("orion.xml")))) {
                assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(incomplete)))
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessage("Bootstrap inputs are unavailable or invalid");
                VcRevision materialRevision = new GitBlobStorage(new GitFileEvents(
                        new GitFile(
                            incomplete,
                            "orion",
                            "refs/heads/main",
                            "material.p12"))).read(new VcRevision.Latest(), operation -> operation.revision());
                assertThat(materialRevision)
                        .isEqualTo(incomplete.retained("orion").index().resolve(new VcRevision.Ref("refs/heads/main")));

                try (NativeGitRepositoryProvider restored = repositoryWith(configuration, backup)) {
                    try (BootstrapContext runtime = openContext(configuration, ENVIRONMENT, borrow(restored))) {
                        assertThat(runtime.signingMaterial().active().alias())
                                .isEqualTo("server-signing-v1");
                        assertThat(runtime.keyMaterial().verify(runtime.signingMaterial().active(),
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
        NativeGitRepositoryProvider backend = NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents());
        try {
            try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
                String configurationRepository = context.repositoryFactory()
                        .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE)
                        .orElseThrow();
                String materialRepository = context.repositoryFactory()
                        .bootstrapRepositoryName(NativeGitRepositoryFactory.MATERIAL_SOURCE)
                        .orElseThrow();

                assertThat(materialRepository).isEqualTo(configurationRepository);
                assertThat(backend.repositoryNames()).containsExactly(configurationRepository);
                assertThat(context.repositoryProvider().repositoryNames()).doesNotContain(configurationRepository);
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
        NativeGitRepositoryProvider backend = NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents());
        try {
            try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
                String configurationRepository = context.repositoryFactory()
                        .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE)
                        .orElseThrow();
                String materialRepository = context.repositoryFactory()
                        .bootstrapRepositoryName(NativeGitRepositoryFactory.MATERIAL_SOURCE)
                        .orElseThrow();

                assertThat(materialRepository).isNotEqualTo(configurationRepository);
                assertThat(backend.repositoryNames())
                        .containsExactlyInAnyOrder(configurationRepository, materialRepository);
                assertThat(context.repositoryProvider().repositoryNames()).isEmpty();
            }
        } finally {
            configurationUpstream.git().close();
            materialUpstream.git().close();
        }
    }

    @Test
    void selectsS3MetadataBackendAndPreservesFileDefault() {
        BootstrapConfiguration configuration = configuration();
        assertThat(new BootstrapConfiguration().getStorage().getLocation()).isEqualTo("file:orion/repos");
        assertThat(new BootstrapConfiguration().getStorage().getEndpoint()).isNull();
        try (S3Transport transport = new S3Transport()) {
            assertThat(
                            BootstrapContext.createRepositoryBackend(
                                    configuration, ENVIRONMENT, transport, testRuntime.unstartedEvents()))
                    .isInstanceOf(
                            pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.class);
        }
        configuration.getStorage().setLocation("s3://bucket/repositories");
        configuration.getStorage().setAuth(Map.of("accessKeyId", "test", "secretAccessKey", "env:S3_SECRET"));
        try (S3Transport transport = new S3Transport();
             pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend backend =
                     BootstrapContext.createRepositoryBackend(
                             configuration, Map.of("S3_SECRET", "test"), transport, testRuntime.unstartedEvents())) {
            assertThat(backend).isNotNull();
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
        assertThatThrownBy(() -> {
            try (S3Transport transport = new S3Transport();
                 pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend ignored =
                         BootstrapContext.createRepositoryBackend(
                                 configuration, Map.of("S3_SECRET", "test"), transport, testRuntime.unstartedEvents())) {
                // Close the client if invalid endpoint validation regresses.
            }
        }).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("S3 endpoint");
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
                 pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend backend =
                         BootstrapContext.createRepositoryBackend(
                                 configuration, Map.of("S3_SECRET", "test"), transport, testRuntime.unstartedEvents())) {
                assertThat(backend.open(pro.deta.orion.schema.orion.v2.RepositoryName.parse("missing")))
                        .isInstanceOf(Result.Failure.class);
                assertThat(backend.exists(pro.deta.orion.schema.orion.v2.RepositoryName.parse("missing")))
                        .isFalse();
                assertThat(requests.get()).isEqualTo(2);
            }
            Files.writeString(yaml, Files.readString(yaml).replace("  endpoint: " + url + "\n", ""));
            configuration = new BootstrapConfigurationReader(yaml.toString()).readConfiguration();
            try (S3Transport transport = new S3Transport();
                 pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend ignored =
                         BootstrapContext.createRepositoryBackend(
                                 configuration, Map.of("S3_SECRET", "test"), transport, testRuntime.unstartedEvents())) {
                assertThat(configuration.getStorage().getEndpoint()).isNull();
            }
        } finally {
            endpoint.stop(0);
        }
    }

    @Test
    void closesOwnedS3BackendWhenBootstrapFails() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setPath("");
        NativeGitRepositoryProvider backend =
                S3NativeGitRepositoryFactory.repositories("s3://bucket/repositories", null,
                        Map.of("accessKeyId", "test", "secretAccessKey", "env:S3_SECRET"),
                        Map.of("S3_SECRET", "test"), testRuntime.unstartedEvents());
        assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, backend))
                .isInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("Bootstrap source path must not be blank");
        assertThatThrownBy(backend::repositoryNames).hasMessageContaining("closed");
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
                .hasMessage("Bootstrap source ref is unavailable: material");

        try (BootstrapContext initialized = openContext(configuration, ENVIRONMENT, true)) {
            keyId = initialized.signingMaterial().active().alias();
            signature = initialized.keyMaterial().sign(initialized.signingMaterial().active(), payload);
            OrionComponent component = runtimeComponent(configuration, initialized);
            try {
                assertThat(component.orionApplicationLifecycle().runApplication()).isEqualTo(RUNNING);
            } finally {
                component.orionApplicationLifecycle().shutdownApplication();
                testRuntime.close();
            }
        }

        try (BootstrapContext restarted = openContext(configuration, ENVIRONMENT)) {
            assertThat(restarted.signingMaterial().active().alias()).isEqualTo(keyId);
            assertThat(restarted.keyMaterial().verify(restarted.signingMaterial().active(),
                    payload, signature)).isTrue();
            OrionComponent component = runtimeComponent(configuration, restarted);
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
        NativeGitRepositoryProvider backend = repositoryWith(
                configuration,
                Map.of("orion.xml", bytes("configuration")));

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend, true)) {
            NativeGitRepository repository = backend.find("orion").valueOrFailure("repository");
            byte[] material =
                    repository
                            .files()
                            .read(
                                    repository.index().resolve(repository.ref("refs/heads/main")),
                                    file -> file.readBytes("material.p12"));

            assertThat(context.signingMaterial().active().alias()).isNotBlank();
            assertThat(material).isNotEmpty();
        }
    }

    @Test
    void rejectsMissingRepositoryMaterialWithoutExplicitCreationRequest() throws Exception {
        BootstrapConfiguration configuration = configuration();
        try (NativeGitRepositoryProvider backend = repositoryWith(
                configuration, Map.of("orion.xml", bytes("configuration")))) {
            assertThatThrownBy(() -> openContext(configuration, ENVIRONMENT, borrow(backend)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Bootstrap inputs are unavailable or invalid");
            VcRevision materialRevision = new GitBlobStorage(new GitFileEvents(
                    new GitFile(
                        backend,
                        "orion",
                        "refs/heads/main",
                        "material.p12"))).read(new VcRevision.Latest(), operation -> operation.revision());
            assertThat(materialRevision)
                    .isEqualTo(backend.retained("orion").index().resolve(new VcRevision.Ref("refs/heads/main")));
        }
    }

    @Test
    void preservesSpecificKeyMaterialFailureAsCause() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(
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
        try (NativeGitRepositoryProvider backend = repositoryWith(configuration,
                Map.of("material.p12", materialBytes(configuration)))) {
            VcRevision firstRevision;
            try (BootstrapContext context = openContext(configuration, ENVIRONMENT, borrow(backend))) {
                assertThat(context.repositoryFactory()
                        .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE)).isPresent();
                OrionVersionedConfigurationStorage storage =
                        new BlobOrionConfigurationStorage(
                                new GitBlobStorage(
                                        context.repositoryFactory()
                                                .fileEvents(
                                                        NativeGitRepositoryFactory
                                                                .CONFIGURATION_SOURCE,
                                                        configuration
                                                                .getBootstrap()
                                                                .getConfiguration())),
                                testRuntime.unstartedEvents());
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
                OrionVersionedConfigurationStorage storage =
                        new BlobOrionConfigurationStorage(
                                new GitBlobStorage(
                                        reopened.repositoryFactory()
                                                .fileEvents(
                                                        NativeGitRepositoryFactory
                                                                .CONFIGURATION_SOURCE,
                                                        configuration
                                                                .getBootstrap()
                                                                .getConfiguration())),
                                testRuntime.unstartedEvents());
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
                NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents())));
    }

    @Test
    void rejectsMissingDirectConfigurationBeforeRuntimeConstruction() {
        BootstrapConfiguration configuration = configuration();
        configuration.getBootstrap().getConfiguration().setLocation(
                tempDir.resolve("configuration-root").toUri().toString());
        configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);

        assertBootstrapFailure(() -> openContext(
                configuration,
                ENVIRONMENT,
                NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents())));
    }

    @Test
    void publishesTheValidatedDirectConfigurationRoot() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Path baseDirectory = tempDir.toRealPath().resolve("runtime");
        Path configurationRoot = baseDirectory.resolve("configuration");
        Files.createDirectories(configurationRoot);
        seedExternalConfiguration(configurationRoot, bytes("configuration"));
        configuration.getBootstrap().setBaseDir(baseDirectory.toString());
        configuration.getBootstrap().getConfiguration().setLocation("configuration");
        configuration.getBootstrap().getConfiguration().setPath("./orion.xml");
        configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);
        NativeGitRepositoryProvider backend = repositoryWith(
                configuration,
                Map.of("material.p12", materialBytes(configuration)));

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            var source = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE);

            assertThat(source).isPresent();
            assertThat(NativeGitRepositoryFactory.repositoryPath(
                    configuration.getBootstrap().getConfiguration().getPath())).isEqualTo("orion.xml");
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
        configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(true);
        NativeGitRepositoryProvider backend = repositoryWith(
                configuration, Map.of("material.p12", materialBytes(configuration)));
        assertBootstrapFailure(() -> {
            try (BootstrapContext ignored = openContext(configuration, ENVIRONMENT, backend)) {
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
                NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents())));
    }

    @Test
    void rejectsWrongMaterialPasswordBeforeRuntimeConstruction() throws Exception {
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(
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
        try (NativeGitRepositoryProvider backend = repositoryWith(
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
                activeKeyId = context.signingMaterial().active().alias();
            }
            try (BootstrapContext context = openContext(configuration, environment, borrow(backend))) {
                assertThat(context.signingMaterial().active().alias()).isEqualTo(activeKeyId);
            }
        }
    }

    @Test
    void rejectsInsecureDirectFileMaterialWithoutDisclosingItsPath() throws Exception {
        assumeTrue(Files.getFileStore(tempDir).supportsFileAttributeView("posix"));
        BootstrapConfiguration configuration = configuration();
        NativeGitRepositoryProvider backend = repositoryWith(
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
    void keepsSharedBootstrapWithoutPersistingAProxyAlias() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("adoption", Map.of("orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        configuration.getBootstrap().getKeyMaterial().setLocation("git+" + upstream.bare().toUri());
        AdoptionStorage storage = new AdoptionStorage(xml());
        try (var ignored = upstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT,
                     NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents()))) {
            var source = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE);
            OrionDocument adopted = adopt(context, storage);
            assertThat(adopted.system().proxies()).isEmpty();
            assertThat(adopted.system().secrets()).isEmpty();
            assertThat(adopt(context, storage)).isEqualTo(adopted);
            assertThat(storage.saves).isZero();
            assertThat(context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE))
                    .isEqualTo(source);
            assertThat(context.repositoryProvider().repositoryNames()).isEmpty();
            assertThat(context.repositoryProvider().isPublicRepositoryName(source.orElseThrow()))
                    .isFalse();
            assertThat(storage.content).isEqualTo(xml());
        }
    }

    @Test
    void keepsBootstrapRevisionUnchangedAcrossRestart() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("durable-adoption", Map.of("orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        configuration.getBootstrap().getKeyMaterial().setLocation("git+" + upstream.bare().toUri());
        try (var ignored = upstream.git()) {
            OrionDocument adopted;
            VcRevision adoptedRevision;
            try (BootstrapContext first = openContext(configuration, ENVIRONMENT,
                    NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents()))) {
                OrionVersionedConfigurationStorage storage =
                        new BlobOrionConfigurationStorage(
                                new GitBlobStorage(
                                        first.repositoryFactory()
                                                .fileEvents(
                                                        NativeGitRepositoryFactory
                                                                .CONFIGURATION_SOURCE,
                                                        configuration
                                                                .getBootstrap()
                                                                .getConfiguration())),
                                testRuntime.unstartedEvents());
                VcRevision initialRevision =
                        storage.load().revision();
                adopted = adopt(first, storage);
                adoptedRevision =
                        storage.load().revision();
                assertThat(adopted.system().proxies()).isEmpty();
                assertThat(adoptedRevision).isEqualTo(initialRevision);
            }
            try (BootstrapContext restarted = openContext(configuration, ENVIRONMENT,
                    NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents()))) {
                OrionVersionedConfigurationStorage storage =
                        new BlobOrionConfigurationStorage(
                                new GitBlobStorage(
                                        restarted
                                                .repositoryFactory()
                                                .fileEvents(
                                                        NativeGitRepositoryFactory
                                                                .CONFIGURATION_SOURCE,
                                                        configuration
                                                                .getBootstrap()
                                                                .getConfiguration())),
                                testRuntime.unstartedEvents());
                assertThat(adopt(restarted, storage)).isEqualTo(adopted);
                assertThat(storage.load().revision())
                        .isEqualTo(adoptedRevision);
                String cache = restarted.repositoryFactory()
                        .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE).orElseThrow();
                assertThat(restarted.repositoryProvider().isPublicRepositoryName(cache)).isFalse();
            }
        }
    }

    @Test
    void reloadsAConcurrentWinnersAdoptionWithoutOverwritingIt() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.CONCURRENT_WINNER, true);
    }

    @ParameterizedTest
    @ValueSource(strings = {"material", "configuration"})
    void rechecksConfigurationWhenTheRepositoryAdvancesBeforeAdoptionSave(String changedFile) throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("revision-before-save", Map.of("orion.xml", xml()));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        NativeGitRepositoryProvider backend = repositoryWith(configuration,
                Map.of("material.p12", materialBytes(configuration)));
        Upstream materialUpstream = upstream("material-to-adopt", Map.of("material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getKeyMaterial().setLocation("git+" + materialUpstream.bare().toUri());
        AdoptionStorage storage = new AdoptionStorage(xml());
        OrionDocumentRevision approved = approved(storage);
        AccessControl changedAcl = new AccessControl(List.of(new User(
                "concurrent-user", "", "", "", List.of(), List.of(), List.of())), List.of(), List.of());
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(changedAcl), output);
        byte[] changedXml = output.toByteArray();
        storage.afterLoad = () -> {
            if ("configuration".equals(changedFile)) {
                storage.content = changedXml;
            }
            storage.version++;
        };
        try (Git ignored = upstream.git(); Git ignoredMaterial = materialUpstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            Optional<OrionDocumentRevision> adopted = adoptApproved(context, storage, approved);
            if ("material".equals(changedFile)) {
                assertThat(adopted.orElseThrow().result()
                        .valueOrFailure("Cannot read configuration document")
                        .system().proxies()).hasSize(1);
                assertThat(storage.saves).isEqualTo(1);
                assertThat(OrionDocumentCodec.read(new ByteArrayInputStream(storage.content))
                        .system().proxies()).hasSize(1);
            } else {
                assertThat(adopted).isEmpty();
                assertThat(storage.saves).isZero();
                assertThat(storage.content).isEqualTo(changedXml);
            }
            String cache = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE).orElseThrow();
            assertThat(context.repositoryProvider().isPublicRepositoryName(cache)).isFalse();
        }
    }

    @Test
    void returnsSavedAdoptionWithoutReloadingConfiguration() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.FAIL_RELOAD, false);
    }

    @Test
    void recognizesASavedAdoptionAfterItsResponseWasLost() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.LOST_RESPONSE, true);
    }

    @Test
    void leavesConfigurationAndPrivateBindingsIntactAfterAFailedSave() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.FAIL_SAVE, false);
    }

    @Test
    void defersAdoptionOfANewerRevisionAndPreservesConcurrentConfigurationEdit() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.CONCURRENT_EDIT, true);
    }

    @Test
    void stopsAdoptionWhenTheConfigurationRevisionChanges() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.REPEATED_CONFLICT, false);
    }

    @Test
    void refusesAnUnversionedConfigurationBeforeSavingAdoption() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.UNVERSIONED, false);
    }

    @Test
    void validatesConfigurationBeforeSavingAdoption() throws Exception {
        exerciseAdoptionSave(AdoptionStorage.Mode.INVALID_CONFIGURATION, false);
    }

    private void exerciseAdoptionSave(AdoptionStorage.Mode mode, boolean success) throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("transaction", Map.of("orion.xml", xml()));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        var backend = repositoryWith(configuration,
                Map.of("material.p12", materialBytes(configuration)));
        Upstream materialUpstream = upstream("material-to-adopt", Map.of("material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getKeyMaterial().setLocation("git+" + materialUpstream.bare().toUri());
        AdoptionStorage storage = new AdoptionStorage(xml());
        storage.mode = mode == AdoptionStorage.Mode.INVALID_CONFIGURATION
                ? AdoptionStorage.Mode.NORMAL : mode;
        try (var ignored = upstream.git(); var ignoredMaterial = materialUpstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            OrionDocumentRevision approved = approved(storage);
            storage.mode = mode;
            if (mode == AdoptionStorage.Mode.FAIL_RELOAD) {
                assertThat(adoptApproved(context, storage, approved)).isPresent();
                assertThat(storage.saves).isEqualTo(1);
                storage.mode = AdoptionStorage.Mode.NORMAL;
                assertThat(adopt(context, storage).system().proxies()).hasSize(1);
                assertThat(storage.saves).isEqualTo(1);
            } else if (mode == AdoptionStorage.Mode.CONCURRENT_WINNER
                    || mode == AdoptionStorage.Mode.LOST_RESPONSE
                    || mode == AdoptionStorage.Mode.CONCURRENT_EDIT
                    || mode == AdoptionStorage.Mode.REPEATED_CONFLICT) {
                assertThat(adoptApproved(context, storage, approved)).isEmpty();
                assertThat(storage.saves).isEqualTo(1);
                if (mode == AdoptionStorage.Mode.CONCURRENT_EDIT) {
                    assertThat(OrionDocumentCodec.read(new ByteArrayInputStream(storage.content))
                            .system().accessControl().users()).extracting(User::id).contains("concurrent-user");
                }
                storage.mode = AdoptionStorage.Mode.NORMAL;
                OrionDocument retried = adopt(context, storage);
                assertThat(retried.system().proxies()).hasSize(1);
                if (mode == AdoptionStorage.Mode.CONCURRENT_EDIT) {
                    assertThat(retried.system().accessControl().users()).extracting(User::id)
                            .contains("concurrent-user");
                }
                assertThat(storage.saves).isEqualTo(mode == AdoptionStorage.Mode.CONCURRENT_EDIT
                        || mode == AdoptionStorage.Mode.REPEATED_CONFLICT ? 2 : 1);
            } else if (success) {
                assertThat(adopt(context, storage).system().proxies()).hasSize(1);
                assertThat(adopt(context, storage).system().proxies()).hasSize(1);
                assertThat(storage.saves).isEqualTo(1);
            } else {
                String message = switch (mode) {
                    case UNVERSIONED -> "requires a configuration revision";
                    case INVALID_CONFIGURATION -> "Configuration secret cannot be decrypted";
                    default -> "save failed";
                };
                assertThatThrownBy(() -> adoptApproved(context, storage, approved))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining(message);
                assertThat(OrionDocumentCodec.read(new ByteArrayInputStream(storage.content))
                        .system().proxies()).isEmpty();
                int expectedSaves = switch (mode) {
                    case UNVERSIONED, INVALID_CONFIGURATION -> 0;
                    default -> 1;
                };
                assertThat(storage.saves).isEqualTo(expectedSaves);
                storage.mode = AdoptionStorage.Mode.NORMAL;
                assertThat(adopt(context, storage).system().proxies()).hasSize(1);
            }
            String cache = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE).orElseThrow();
            assertThat(context.repositoryProvider().isPublicRepositoryName(cache)).isFalse();
            assertThat(context.repositoryProvider().repositoryNames()).doesNotContain(cache);
        }
    }

    private static byte[] xml() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(new AccessControl()), output);
        return output.toByteArray();
    }

    private static final class AdoptionStorage implements OrionVersionedConfigurationStorage {
        enum Mode {
            NORMAL, CONCURRENT_WINNER, CONCURRENT_EDIT, LOST_RESPONSE, FAIL_SAVE, FAIL_RELOAD,
            REPEATED_CONFLICT, UNVERSIONED, INVALID_CONFIGURATION
        }

        private byte[] content;
        private int version = 1;
        private int saves;
        private Mode mode = Mode.NORMAL;
        private Runnable afterLoad;

        private AdoptionStorage(byte[] xml) {
            content = xml;
        }

        @Override
        public OrionDocumentRevision load() {
            if (mode == Mode.FAIL_RELOAD && saves > 0) {
                return new OrionDocumentRevision(
                        new Result.Failure<>(Result.FailureCode.GENERAL, "reload failed"),
                        new VcRevision.Absent());
            }
            VcRevision revision =
                    mode == Mode.UNVERSIONED
                            ? new VcRevision.Absent()
                            : new VcRevision.Stored(Integer.toString(version));
            OrionDocument document;
            try {
                document =
                        mode == Mode.INVALID_CONFIGURATION
                                ? new OrionDocument(
                                        new OrionDocument.SystemConfiguration(
                                                new AccessControl(),
                                                Optional.empty(),
                                                List.of(
                                                        new ConfigurationSecret(
                                                                "invalid", "not-an-envelope")),
                                                List.of(),
                                                List.of(),
                                                List.of(), List.of()),
                                        List.of())
                                : OrionDocumentCodec.read(new ByteArrayInputStream(content));
            } catch (IOException failure) {
                return new OrionDocumentRevision(
                        new Result.Failure<>(Result.FailureCode.GENERAL, "invalid XML", failure),
                        new VcRevision.Absent());
            }
            OrionDocumentRevision snapshot = new OrionDocumentRevision(Result.of(document), revision);
            Runnable callback = afterLoad;
            afterLoad = null;
            if (callback != null) {
                callback.run();
            }
            return snapshot;
        }

        @Override
        public OrionDocumentRevision load(VcRevision.Stored revision) {
            OrionDocumentRevision result = load();
            if (!result.result().isFailure() && result.revision().equals(revision)) return result;
            return new OrionDocumentRevision(
                    new Result.Failure<>(Result.FailureCode.NOT_FOUND), new VcRevision.Absent());
        }

        @Override
        public VcRevision.Stored save(VcRevision expected, OrionDocument document, ChangeMetadata metadata) {
            assertThat(expected).isEqualTo(new VcRevision.Stored(Integer.toString(version)));
            saves++;
            if (mode == Mode.FAIL_SAVE) {
                throw new IllegalStateException("save failed");
            }
            if (mode == Mode.REPEATED_CONFLICT) {
                version++;
                throw new OrionConfigurationConcurrentUpdateException("concurrent edit", null);
            }
            if (mode == Mode.CONCURRENT_EDIT) {
                try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                    OrionDocument current = OrionDocumentCodec.read(new ByteArrayInputStream(content));
                    OrionDocumentCodec.write(current.replaceAccessControl(new AccessControl(
                            List.of(new User("concurrent-user", null, null, null, List.of(), List.of(), List.of())),
                            List.of(), List.of())), output);
                    content = output.toByteArray();
                } catch (IOException failure) {
                    throw new IllegalStateException(failure);
                }
                version++;
                mode = Mode.NORMAL;
                throw new OrionConfigurationConcurrentUpdateException("concurrent edit", null);
            }
            try (ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                OrionDocumentCodec.write(document, output);
                content = output.toByteArray();
            } catch (IOException failure) {
                throw new IllegalStateException(failure);
            }
            version++;
            if (mode == Mode.CONCURRENT_WINNER) {
                throw new OrionConfigurationConcurrentUpdateException("another bootstrap won", null);
            }
            if (mode == Mode.LOST_RESPONSE) {
                throw new IllegalStateException("response lost");
            }
            return new VcRevision.Stored(Integer.toString(version));
        }

    }

    @Test
    void runtimeActivatesBootstrapWithoutCreatingAProxyAlias() throws Exception {
        BootstrapConfiguration configuration = configuration();
        Upstream upstream = upstream("runtime-adoption", Map.of("orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        configuration.getBootstrap().getConfiguration().setLocation("git+" + upstream.bare().toUri());
        configuration.getBootstrap().getKeyMaterial().setLocation("git+" + upstream.bare().toUri());
        try (var ignored = upstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT)) {
            var component = runtimeComponent(configuration, context);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication())
                        .isEqualTo(RUNNING);
                var storage =
                        new BlobOrionConfigurationStorage(
                                new GitBlobStorage(
                                        context.repositoryFactory()
                                                .fileEvents(
                                                        NativeGitRepositoryFactory
                                                                .CONFIGURATION_SOURCE,
                                                        configuration
                                                                .getBootstrap()
                                                                .getConfiguration())),
                                testRuntime.unstartedEvents());
                var snapshot = storage.load();
                assertThat(snapshot.result().valueOrFailure("Cannot read configuration document")
                        .system().proxies()).isEmpty();
                assertThatThrownBy(() -> context.repositoryFactory().adoptProvisional(
                        OrionDocument.withAccessControl(new AccessControl()), component.configurationSecrets()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("provisional phase");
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
        NativeGitRepositoryProvider backend = repositoryWith(configuration, Map.of(
                "orion.xml", xml(),
                "material.p12", materialBytes(configuration)));
        NativeGitRepository repository = backend.find("orion").valueOrFailure("configuration repository");

        try (BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            OrionComponent component = runtimeComponent(configuration, context);
            String approvedCommit = repository.refs().get("refs/heads/main");
            configuration.getBootstrap().getConfiguration().setCreateDefaultIfMissing(false);
            switch (change) {
                case "invalid-xml" ->
                        {
                    FileTestSupport.initialize(repository, "refs/heads/main");
                    try (GitFileAccess fileAccess =
                            repository.files().open(repository.index().resolve(repository.ref("refs/heads/main")))) {
                        fileAccess.write("orion.xml", bytes("<not-valid-xml"));
                        repository.refUpdate(
                                repository.ref("refs/heads/main"),
                                fileAccess.revision(),
                                fileAccess.commit(
                                        new VcChangeDescription(
                                                VcChangeAuthor.EMPTY,
                                                "invalid update after bootstrap input load")));
                    }
        }
                case "missing-primary" ->
                        {
                    FileTestSupport.initialize(repository, "refs/heads/main");
                    try (GitFileAccess fileAccess =
                            repository.files().open(repository.index().resolve(repository.ref("refs/heads/main")))) {
                        fileAccess.delete("orion.xml");
                        repository.refUpdate(
                                repository.ref("refs/heads/main"),
                                fileAccess.revision(),
                                fileAccess.commit(
                                        new VcChangeDescription(
                                                VcChangeAuthor.EMPTY,
                                                "remove primary configuration after bootstrap input load")));
                    }
        }
                case "deleted-ref" -> assertThat(repository.publishRefs(List.of(RefUpdate.fromWire(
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
        NativeGitRepositoryProvider backend = repositoryWith(configuration, Map.of(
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
                    repository.files().open(repository.index().resolve(repository.ref("refs/heads/main")))) {
                fileAccess.write("orion.xml", output.toByteArray());
                repository.refUpdate(
                        repository.ref("refs/heads/main"),
                        fileAccess.revision(),
                        fileAccess.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY,
                                        "valid update after bootstrap input load")));
            }

            OrionComponent component = runtimeComponent(configuration, context);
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
        NativeGitRepositoryProvider backend = NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents());

        try (Git ignored = upstream.git();
             Git ignoredUnrelated = unrelatedUpstream.git();
             BootstrapContext context = openContext(configuration, ENVIRONMENT, backend)) {
            String cache = context.repositoryFactory()
                    .bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE).orElseThrow();
            NativeGitRepository source = context.repositoryProvider().openForWrite(cache)
                    .valueOrFailure("remote configuration source");
            OrionComponent component = runtimeComponent(configuration, context);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication()).isEqualTo(RUNNING);
                FileTestSupport.initialize(source, "refs/heads/main");
                try (GitFileAccess fileAccess =
                        source.files().open(source.index().resolve(source.ref("refs/heads/main")))) {
                    fileAccess.write("orion.xml", bytes("<not-valid-xml"));
                    source.refUpdate(
                            source.ref("refs/heads/main"),
                            fileAccess.revision(),
                            fileAccess.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "invalid B after activating A")));
                }

                String invalidB = source.refs().get("refs/heads/main");

                testRuntime.awaitEvents();
                assertThat(component.configurationEditor().current().result()
                        .valueOrFailure("Cannot read configuration document")).isEqualTo(first);
                assertThat(source.refs().get("refs/heads/main")).isEqualTo(invalidB);
                assertThat(context.repositoryProvider().isPublicRepositoryName(cache)).isFalse();

                assertThat(context.repositoryFactory().retry(
                        unrelated.alias(), () -> first, component.configurationSecrets()).isFailure()).isFalse();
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
                        source.files().open(source.index().resolve(source.ref("refs/heads/main")))) {
                    fileAccess.write("orion.xml", output.toByteArray());
                    source.refUpdate(
                            source.ref("refs/heads/main"),
                            fileAccess.revision(),
                            fileAccess.commit(
                                    new VcChangeDescription(
                                            VcChangeAuthor.EMPTY, "valid C after invalid B")));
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
            var component = runtimeComponent(configuration, context);
            var lifecycle = component.orionApplicationLifecycle();
            try {
                assertThat(lifecycle.runApplication())
                        .isEqualTo(RUNNING);
                OrionVersionedConfigurationStorage local =
                        new BlobOrionConfigurationStorage(
                                new GitBlobStorage(
                                        context.repositoryFactory()
                                                .fileEvents(
                                                        NativeGitRepositoryFactory
                                                                .CONFIGURATION_SOURCE,
                                                        configuration
                                                                .getBootstrap()
                                                                .getConfiguration())),
                                testRuntime.unstartedEvents());
                assertThat(
                                local.load()
                                        .result().valueOrFailure("Cannot read configuration document")
                                        .system().proxies()).hasSize(remoteMaterial ? 1 : 0);
                assertThatThrownBy(() -> context.repositoryFactory().adoptProvisional(
                        OrionDocument.withAccessControl(new AccessControl()), component.configurationSecrets()))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("provisional phase");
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
            var component = runtimeComponent(configuration, context);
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

    private OrionDocument adopt(BootstrapContext context, OrionVersionedConfigurationStorage storage) {
        return adoptApproved(context, storage, approved(storage)).orElseThrow().result()
                .valueOrFailure("Cannot read configuration document");
    }

    private Optional<OrionDocumentRevision> adoptApproved(
            BootstrapContext context,
            OrionVersionedConfigurationStorage storage,
            OrionDocumentRevision approved) {
        return BootstrapContext.adoptProxies(
                new OrionConfigurationEditor(
                        storage, context.keyMaterial(),
                        testRuntime.unstartedEvents()),
                context.repositoryFactory(), context.keyMaterial(), approved);
    }

    private static OrionDocumentRevision approved(OrionVersionedConfigurationStorage storage) {
        return storage.load();
    }

    private OrionComponent runtimeComponent(
            BootstrapConfiguration configuration, BootstrapContext context) throws Exception {
        return DaggerOrionComponent.builder()
                .bootstrapConfiguration(configuration)
                .rootPasswordReset(new RootPasswordReset(false))
                .signingMaterial(context.signingMaterial())
                .keyMaterial(context.keyMaterial())
                .eventManager(testRuntime.unstartedEvents())
                .sshHostKeyProvider(context.sshHostKeys(List.of()))
                .nativeGitRepositoryProvider(context.repositoryFactory())
                .configuredRepositoryFactory(context.storageFactory())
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

    private NativeGitRepositoryProvider repositoryWith(
            BootstrapConfiguration configuration,
            Map<String, byte[]> files) throws Exception {
        NativeGitRepositoryProvider backend = NativeGitRepositoryProvider.inMemory(testRuntime.unstartedEvents());
        NativeGitRepository repository = backend.create("orion").valueOrFailure("create repository");
        FileTestSupport.initialize(
                repository, configuration.getBootstrap().getConfiguration().selectedRef());
        try (GitFileAccess fileAccess =
                repository
                        .files()
                        .open(
                                repository.index().resolve(repository.ref(
                                        configuration
                                                .getBootstrap()
                                                .getConfiguration()
                                                .selectedRef())))) {
            for (Map.Entry<String, byte[]> fileEntry : files.entrySet()) {
                fileAccess.write(fileEntry.getKey(), fileEntry.getValue());
            }
            repository.refUpdate(
                    repository.ref(configuration.getBootstrap().getConfiguration().selectedRef()),
                    fileAccess.revision(),
                    fileAccess.commit(
                            new VcChangeDescription(
                                    VcChangeAuthor.EMPTY, "seed bootstrap inputs")));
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
                    modification.generateKey(KeyMaterialBootstrap.signingMaterial(
                            configuration.getBootstrap().getKeyMaterial()).active().alias(),
                            Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                    for (KeyMaterialId descriptor : descriptors) {
                        modification.generateKey(descriptor.alias(), Set.of(KeyMaterialPurpose.SSH_HOST),
                                KeyMaterialAlgorithm.RSA, 2048);
                    }
                    modification.commit(VcChangeDescription.EMPTY);
                }
            }
            return store.readBytes(new VcRevision.Latest());
        }
    }

    private void seedMaterial(BootstrapConfiguration configuration) throws Exception {
        try (NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.file(
                new ConfigurationContext(configuration).getFileGitStoragePath(), testRuntime.unstartedEvents())) {
            NativeGitRepository repository = provider.create("orion").valueOrFailure("material repository");
            String branch = configuration.getBootstrap().getKeyMaterial().selectedRef();
            FileTestSupport.initialize(repository, branch);
            try (GitFileAccess operation = repository.files().open(repository.index().resolve(repository.ref(branch)))) {
                operation.write("material.p12", materialBytes(configuration));
                repository.refUpdate(repository.ref(branch), operation.revision(),
                        operation.commit(VcChangeDescription.EMPTY));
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
