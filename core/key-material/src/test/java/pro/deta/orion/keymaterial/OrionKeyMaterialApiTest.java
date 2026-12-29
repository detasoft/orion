package pro.deta.orion.keymaterial;

import pro.deta.orion.util.VcResourceModified;

import pro.deta.orion.keymaterial.KeyMaterialTestRuntime.TestBlobStorage;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.read;
import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.write;
import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.revision;


import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.storage.BlobStorageConflictException;
import pro.deta.orion.storage.InMemoryBlobStorage;

import pro.deta.orion.event.type.OrionEvent;
import pro.deta.orion.event.OrionEventManager;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.crypto.KeyGenerator;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionKeyMaterialApiTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final KeyMaterialTestRuntime runtime = new KeyMaterialTestRuntime();


    private final KeyMaterialId SIGNING =
            new KeyMaterialId("signing", 1);
    private final KeyMaterialId OTHER = new KeyMaterialId("other", 1);
    private final KeyMaterialId IDENTITY = new KeyMaterialId("https", 1);
    private final KeyMaterialId ROOT = new KeyMaterialId("root", 1);

    @Test
    void opensTheStore() throws Exception {
        assertThatThrownBy(new OrionKeyMaterial()::revision).isInstanceOf(IllegalStateException.class);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             OrionKeyMaterial keys = OrionKeyMaterial.open(new KeyMaterialRepository(
                     new TestBlobStorage(runtime.events), new KeyMaterialCodec(options), runtime.events))) {
            assertThat(keys.revision()).isNotBlank();
        }
    }

    @Test
    void keySpecBuilderRefusesToMixAChainWithGenerationParameters() {
        assertThatThrownBy(() -> KeySpec.builder().size(2048).buildChain())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Cannot mix");
        assertThatThrownBy(() -> KeySpec.builder().issuer(Optional.of(ROOT)).build())
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("buildChain");
    }

    @Test
    void keySpecBuilderRefusesAChainThatIncludesItsRoot() throws Exception {
        TestCertificateChain.Authority root = TestCertificateChain.root("Builder root");
        X509Certificate leaf = TestCertificateChain.leaf("leaf", TestCertificateChain.keyPair(), root);
        assertThatThrownBy(() -> KeySpec.builder().chain(List.of(leaf, root.certificate())).buildChain())
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("must not include the issuer root");
    }

    @Test
    void refusesATlsContextForAKeyWithoutTheTlsPurpose() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             OrionKeyMaterial keys = OrionKeyMaterial.open(new KeyMaterialRepository(
                     new TestBlobStorage(runtime.events), new KeyMaterialCodec(options), runtime.events))) {
            keys.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.EC, 0));
            assertThatThrownBy(() -> keys.createTlsContext(SIGNING, Optional.empty(), List.of()))
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("purpose does not match");
        }
    }

    @Test
    void containsReportsAbsentAndDeletedAliasesAndRejectsAMissingVersion() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             OrionKeyMaterial keys = OrionKeyMaterial.open(new KeyMaterialRepository(
                     new TestBlobStorage(runtime.events), new KeyMaterialCodec(options), runtime.events))) {
            keys.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.EC, 0));
            assertThat(keys.contains(SIGNING)).isTrue();
            assertThat(keys.contains(OTHER)).isFalse();
            assertThatThrownBy(() -> keys.contains(new KeyMaterialId("signing", 2)))
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("version not found");

            keys.delete(SIGNING);
            assertThat(keys.contains(SIGNING)).isFalse();
        }
    }

    @Test
    void releasesStateMonitorDuringStoreWriteAndChangePublication() throws Exception {
        AtomicReference<OrionKeyMaterial> materialRef =
                new AtomicReference<>();
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            InMemoryBlobStorage store = new TestBlobStorage(runtime.events) {
                @Override
                protected VcRevision.Stored commitSnapshot(BlobStorageOperations operation,
                    VcChangeDescription description) throws IOException {
                    assertReadable(executor, materialRef.get());
                    return super.commitSnapshot(operation, description);
                }
            };
            try (OrionKeyMaterial material = open(store, new OrionEventManager() {
                @Override
                public boolean isRunning() { return true; }
                @Override
                public void publish(Object key, OrionEvent event) {
                    assertReadable(executor, materialRef.get());
                }
            })) {
                materialRef.set(material);
                material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                        KeyMaterialAlgorithm.RSA, 2048));
                assertThat(material.revision()).isEqualTo("2");
                assertThat(material.contains(SIGNING)).isTrue();
            }
        }
    }

    @Test
    void releasesStateMonitorBeforePublishingReloadChanges() throws Exception {
        TestBlobStorage store = new TestBlobStorage(runtime.events);
        AtomicReference<OrionKeyMaterial> readerRef =
                new AtomicReference<>();
        try (ExecutorService executor = Executors.newSingleThreadExecutor();
                OrionKeyMaterial reader = open(store, new OrionEventManager() {
                @Override
                public boolean isRunning() { return true; }
                    @Override
                    public void publish(Object key, OrionEvent event) {
                        assertReadable(executor, readerRef.get());
                    }
                });
                OrionKeyMaterial writer = open(store.anotherOwner())) {
            readerRef.set(reader);
            writer.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            reader.reload(revision(store));
            assertThat(reader.contains(SIGNING)).isTrue();
        }
    }

    @Test
    void reloadsTheStoreOnlyAfterAWriteInProgressIsAccepted() throws Exception {
        AtomicReference<OrionKeyMaterial> materialRef = new AtomicReference<>();
        AtomicReference<Future<?>> reload = new AtomicReference<>();
        AtomicInteger changes = new AtomicInteger();
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            InMemoryBlobStorage store = new TestBlobStorage(runtime.events) {
                /** Like Git, the store can be read while a write is in progress. */
                @Override
                protected boolean canOpenSnapshotDuringCommit() {
                    return true;
                }

                @Override
                protected VcRevision.Stored commitSnapshot(BlobStorageOperations operation,
                        VcChangeDescription description) throws IOException {
                    VcRevision.Stored saved = super.commitSnapshot(operation, description);
                    reload.set(executor.submit(() -> {
                        materialRef.get().reload(saved.value());
                        return null;
                    }));
                    try {
                        reload.get().get(500, TimeUnit.MILLISECONDS);
                    } catch (TimeoutException expected) {
                        // The reload waits for this write to be accepted.
                    } catch (InterruptedException | ExecutionException failure) {
                        throw new IOException(failure);
                    }
                    return saved;
                }
            };
            OrionEventManager events = runtime.events;
            events.subscribe(KeyMaterialChanged.class, event -> changes.incrementAndGet());
            events.onStart();
            try (OrionKeyMaterial material = open(store, events)) {
                materialRef.set(material);
                material.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                        KeyMaterialAlgorithm.RSA, 2048));
                reload.get().get(2, TimeUnit.SECONDS);
                events.awaitIdle();
                assertThat(material.contains(SIGNING)).isTrue();
                assertThat(changes).hasValue(1);
            } finally {
                events.onStop();
            }
        }
    }

    private static void assertReadable(ExecutorService executor, OrionKeyMaterial material) {
        try {
            executor.submit(material::revision).get(2, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new AssertionError("KMS state monitor is held during publication or persistence", failure);
        }
    }

    @Test
    void rejectsOpeningMaterialWithoutAnEventManager() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password())) {
            assertThatThrownBy(() -> OrionKeyMaterial.open(new KeyMaterialRepository(
                    store,
                    new KeyMaterialCodec(options),
                    null)))
                    .isInstanceOf(NullPointerException.class);
        }
    }

    @Test
    void savesMaterialWithAnUnstartedRunningAndStoppedEventManager() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        OrionEventManager events = runtime.events;
        List<Set<String>> changes = new java.util.concurrent.CopyOnWriteArrayList<>();
        events.subscribe(KeyMaterialChanged.class, event -> changes.add(event.resources()));
        try (OrionKeyMaterial material = open(store, events)) {
            material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            assertThat(changes).isEmpty();
            events.onStart();
            material.generate("other", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            events.awaitIdle();
            assertThat(changes).containsExactly(Set.of(OTHER.alias()));
            events.onStop();
            material.delete(OTHER);
            assertThat(changes).containsExactly(Set.of(OTHER.alias()));
            assertThat(material.contains(SIGNING)).isTrue();
            assertThat(material.contains(OTHER)).isFalse();
            assertThat(material.revision()).isEqualTo("4");
        } finally {
            if (events.isRunning()) events.onStop();
        }
    }

    @Test
    void inventoriesKeysAndTrustAnchorsByExactIdAfterReopening() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialId cipher = new KeyMaterialId("cipher", 1);
        TestCertificateChain.Authority root = TestCertificateChain.root("Inventory root");
        try (OrionKeyMaterial material = open(store)) {
            material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            material.generate("cipher", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                    KeyMaterialAlgorithm.AES, 256));
            material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA,
                    root.certificate());
        }
        try (OrionKeyMaterial material = open(store)) {
            assertThat(material.inventory()).containsExactlyInAnyOrder(SIGNING, cipher, ROOT);
            assertThat(material.contains(ROOT)).isTrue();
            assertThat(material.read(ROOT).trustedCertificate()).isEqualTo(root.certificate());
            assertThat(material.read(SIGNING).keyPair().getPrivate()).isNotNull();
            assertThat(material.read(cipher).content()).isInstanceOf(KeyStore.SecretKeyEntry.class);
        }
    }

    @Test
    void enforcesEntryKindsAtOperationsUsingTheCommonDescriptor() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        TestCertificateChain.Authority root = TestCertificateChain.root("Operation root");
        try (OrionKeyMaterial material = open(store)) {
            assertThatThrownBy(() -> KeySpec.of(Set.of(KeyMaterialPurpose.TRUST_ANCHOR),
                    KeyMaterialAlgorithm.RSA,
                    2048)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Trust anchors");
            assertThatThrownBy(() -> material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR),
                    KeyMaterialAlgorithm.RSA, root.keyPair()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Trust anchors");
            assertThatThrownBy(() -> material.add("signing", Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, root.certificate()))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("TRUST_ANCHOR");
            material.generate("https", KeySpec.of(Set.of(KeyMaterialPurpose.TLS_IDENTITY),
                    KeyMaterialAlgorithm.RSA,
                    2048));
            material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA,
                    root.certificate());
            KeyMaterialEntry rootEntry = material.read(ROOT);
            assertThatThrownBy(rootEntry::keyPair).isInstanceOf(GeneralSecurityException.class);
            KeyMaterialEntry identityEntry = material.read(IDENTITY);
            assertThatThrownBy(identityEntry::trustedCertificate)
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("Trusted certificate");
            KeyMaterialId issued = material.installCertificateChain(IDENTITY, chain(
                    List.of(TestCertificateChain.leaf("example.test", identityEntry.keyPair(), root)),
                    Optional.of(ROOT)));
            assertThatThrownBy(() -> material.createTlsContext(ROOT, Optional.empty(), List.of()))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("purpose");
            assertThatThrownBy(() -> material.createTlsContext(issued, Optional.of(issued), List.of()))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("purpose");
            assertThatThrownBy(() -> material.createTlsContext(issued, Optional.empty(), List.of(issued)))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("purpose");
            assertThat(material.createTlsContext(issued, Optional.of(ROOT), List.of(ROOT)).getProtocol())
                    .isEqualTo("TLS");
        }
    }

    @Test
    void persistsPurposeSetsAndSearchesForAllRequestedFlagsAfterReload() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        Set<KeyMaterialPurpose> signingAndHost =
                Set.of(KeyMaterialPurpose.SERVER_SIGNING, KeyMaterialPurpose.SSH_HOST);
        Set<KeyMaterialPurpose> trustAndCa =
                Set.of(KeyMaterialPurpose.TRUST_ANCHOR, KeyMaterialPurpose.CERTIFICATE_AUTHORITY);
        KeyMaterialId shared = new KeyMaterialId("shared", 1);
        KeyMaterialId trusted = new KeyMaterialId("shared-root", 1);
        TestCertificateChain.Authority root = TestCertificateChain.root("Shared root");
        try (OrionKeyMaterial material = open(store)) {
            material.generate("shared", KeySpec.of(signingAndHost, KeyMaterialAlgorithm.RSA, 2048));
            material.generate("other", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            material.add("shared-root", trustAndCa, KeyMaterialAlgorithm.RSA, root.certificate());
        }
        try (OrionKeyMaterial material = open(store)) {

            assertThat(material.read(trusted).purposes()).containsAll(trustAndCa);
            assertThat(material.read(shared).purposes()).containsAll(signingAndHost);
            assertThat(material.contains("shared", signingAndHost)).isTrue();
            assertThat(material.contains("shared", trustAndCa)).isFalse();
            assertThat(material.contains("missing", signingAndHost)).isFalse();
            KeyMaterialId signing = new KeyMaterialId("shared", 1);
            byte[] payload = "multi-purpose key".getBytes(StandardCharsets.UTF_8);
            assertThat(material.verify(signing, payload, material.sign(signing, payload))).isTrue();
            material.delete(signing);
            assertThat(material.contains("shared", Set.of())).isFalse();

            assertThat(material.inventory()).doesNotContain(shared).hasSize(2);
        }
    }

    @Test
    void certificateUpdatesPreserveEveryStoredPurpose() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        Set<KeyMaterialPurpose> identityPurposes =
                Set.of(KeyMaterialPurpose.TLS_IDENTITY, KeyMaterialPurpose.SERVER_SIGNING);
        Set<KeyMaterialPurpose> rootPurposes =
                Set.of(KeyMaterialPurpose.TRUST_ANCHOR, KeyMaterialPurpose.CERTIFICATE_AUTHORITY);
        TestCertificateChain.Authority root = TestCertificateChain.root("Root");
        TestCertificateChain.Authority renewed = TestCertificateChain.root("Renewed root");
        KeyMaterialId identity = new KeyMaterialId(IDENTITY.alias(), 2);
        KeyMaterialId issuer = new KeyMaterialId(ROOT.alias(), 2);
        try (OrionKeyMaterial material = open(store)) {
            material.generate(IDENTITY.alias(), KeySpec.of(identityPurposes, KeyMaterialAlgorithm.RSA, 2048));
            material.add(ROOT.alias(), rootPurposes, KeyMaterialAlgorithm.RSA, root.certificate());
            X509Certificate leaf =
                    TestCertificateChain.leaf("example.test", material.read(IDENTITY).keyPair(), renewed);
            assertThat(material.saveTrustAnchor(ROOT, renewed.certificate())).isEqualTo(issuer);
            assertThat(material.installCertificateChain(IDENTITY, chain(List.of(leaf), Optional.of(issuer))))
                    .isEqualTo(identity);
        }
        try (OrionKeyMaterial material = open(store)) {
            assertThat(material.read(identity).purposes()).isEqualTo(identityPurposes);
            assertThat(material.read(issuer).purposes()).isEqualTo(rootPurposes);
            assertThat(material.read(IDENTITY).certificateChain()).hasSize(1);
            assertThat(material.read(ROOT).trustedCertificate()).isEqualTo(root.certificate());
            assertThat(material.createTlsContext(identity, Optional.of(issuer), List.of(ROOT)).getProtocol())
                    .isEqualTo("TLS");
        }
    }

    @Test
    void publishesGeneratedKeysTogetherAndSignsAfterReload() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialId host = new KeyMaterialId("ssh", 1);
        byte[] payload = "token".getBytes(StandardCharsets.UTF_8);
        byte[] signature;
        byte[] publicKey;
        try (OrionKeyMaterial material = open(store)) {
            assertThat(material.revision()).isEqualTo("1");
            assertThat(material.prepare(List.of(
                    new KeyRequest(SIGNING, KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                            KeyMaterialAlgorithm.RSA, 2048)),
                    new KeyRequest(host, KeySpec.of(Set.of(KeyMaterialPurpose.SSH_HOST),
                            KeyMaterialAlgorithm.RSA, 2048))))).containsExactly(SIGNING, host);

            assertThat(material.revision()).isEqualTo("2");
            assertThat(revision(store)).isEqualTo("2");

            assertThat(material.sshHostKeyPairs(List.of())).hasSize(1);
            signature = material.sign(SIGNING, payload);
            publicKey = material.read(SIGNING).publicKey().getEncoded();
        }

        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.revision()).isEqualTo("2");
            assertThat(reloaded.read(SIGNING).publicKey().getEncoded()).isEqualTo(publicKey);
            assertThat(reloaded.verify(SIGNING, payload, signature)).isTrue();
            assertThat(reloaded.verify(SIGNING, new byte[]{1}, signature)).isFalse();
        }
    }

    @Test
    void reportsChangedAliasesOnlyAfterACommittedModification() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        List<KeyMaterialChanged> changes = new ArrayList<>();
        OrionEventManager events = runtime.events;
        events.subscribe(KeyMaterialChanged.class, changes::add);
        events.onStart();
        try (OrionKeyMaterial material = open(store, events)) {
            X509Certificate root = TestCertificateChain.root("Root").certificate();
            assertThatThrownBy(() -> material.add("root", Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, root)).isInstanceOf(IllegalArgumentException.class);
            events.awaitIdle();
            assertThat(changes).isEmpty();

            material.prepare(List.of(
                    new KeyRequest(SIGNING, KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                            KeyMaterialAlgorithm.RSA, 2048)),
                    new KeyRequest(OTHER, KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                            KeyMaterialAlgorithm.RSA, 2048))));
            material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA, root);

            events.awaitIdle();
            assertThat(changes).extracting(KeyMaterialChanged::resources)
                    .containsExactly(Set.of(SIGNING.alias(), OTHER.alias()), Set.of(ROOT.alias()));
        } finally {
            events.onStop();
        }
    }

    @Test
    void importsSecretKeyAndAuthenticatesEnvelopesAfterReload() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        ConfigurationSecretContext context = new ConfigurationSecretContext("github-token", "access-token");
        byte[] plaintext = "password".getBytes(StandardCharsets.UTF_8);
        KeyMaterialId cipher;
        ConfigurationSecretEnvelope envelope;
        try (OrionKeyMaterial material = open(store)) {
            cipher = material.configurationCipherKey();
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256);
            material.add(cipher.alias(), Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                    KeyMaterialAlgorithm.AES,
                    generator.generateKey());
            envelope = material.seal(cipher, plaintext, context);
            assertThat(material.revision()).isEqualTo("2");
        }

        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.open(cipher, envelope, context)).isEqualTo(plaintext);
            assertThatThrownBy(() -> reloaded.open(cipher, envelope,
                    new ConfigurationSecretContext("other-token", "access-token")))
                    .isInstanceOfSatisfying(ConfigurationSecretException.class, failure ->
                            assertThat(failure.reason())
                                    .isEqualTo(ConfigurationSecretException.Reason.AUTHENTICATION_FAILED));
        }
    }

    @Test
    void importsPemAndClearsBothAcceptedAndRejectedInput() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyPair imported = TestCertificateChain.keyPair();
        char[] pem = ("-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(imported.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n").toCharArray();
        char[] rejected = "invalid private key".toCharArray();
        try (OrionKeyMaterial material = open(store)) {
            assertThatThrownBy(() -> material.addRsaPrivateKey("other",
                    Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    rejected)).isInstanceOf(IllegalArgumentException.class);
            assertThat(rejected).containsOnly('\0');
            material.addRsaPrivateKey("signing", Set.of(KeyMaterialPurpose.SERVER_SIGNING), pem);
            assertThat(pem).containsOnly('\0');
        }

        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.read(SIGNING).publicKey().getEncoded())
                    .isEqualTo(imported.getPublic().getEncoded());
            assertThat(reloaded.contains(OTHER)).isFalse();
        }
    }

    @Test
    void clearsPemInputWhenTheKeyMaterialIsAlreadyClosed() throws Exception {
        OrionKeyMaterial material = open(new TestBlobStorage(runtime.events));
        material.close();
        char[] pem = "never parsed".toCharArray();
        assertThatThrownBy(() -> material.addRsaPrivateKey("signing",
                Set.of(KeyMaterialPurpose.SERVER_SIGNING), pem))
                .isInstanceOf(IllegalStateException.class);
        assertThat(pem).containsOnly('\0');
    }

    @Test
    void fixesThePurposesWhenTheSpecIsCreated() throws Exception {
        try (OrionKeyMaterial material = open(new TestBlobStorage(runtime.events))) {
            Set<KeyMaterialPurpose> purposes = java.util.EnumSet.of(KeyMaterialPurpose.CONFIGURATION_CIPHER);
            KeySpec spec = KeySpec.of(purposes, KeyMaterialAlgorithm.AES, 256);
            purposes.clear();
            KeyMaterialId id = material.generate("cipher", spec);
            assertThat(material.read(id).purposes()).containsExactly(KeyMaterialPurpose.CONFIGURATION_CIPHER);
        }
    }

    @Test
    void keepsExtraAttributesWhenANewVersionReplacesAKey() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        java.security.PKCS12Attribute note = new java.security.PKCS12Attribute("2.25.1", "operator note");
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("EC");
        try (OrionKeyMaterial material = open(store)) {
            material.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.EC, 0));
            KeyStore.PrivateKeyEntry generated = (KeyStore.PrivateKeyEntry) material.read(SIGNING).content();
            Set<KeyStore.Entry.Attribute> attributes = new java.util.HashSet<>(generated.getAttributes());
            attributes.add(note);
            KeyMaterialId annotated = material.write(change -> change.add("signing",
                    new KeyStore.PrivateKeyEntry(
                    generated.getPrivateKey(), generated.getCertificateChain(), attributes)));
            material.rotate(annotated, generator.generateKeyPair());
        }
        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.read(new KeyMaterialId("signing", 3)).content().getAttributes()).contains(note);
        }
    }

    @Test
    void keepsTheSavedIssuerWhenAChainIsRejectedAndReusesItOnRetry() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        TestCertificateChain.Authority root = TestCertificateChain.root("Public Root");
        TestCertificateChain.Authority intermediate = TestCertificateChain.intermediate("Intermediate", root);
        KeyPair keyPair = TestCertificateChain.keyPair();
        X509Certificate leaf = TestCertificateChain.leaf("orion.example", keyPair, intermediate);
        X509Certificate wrongLeaf = TestCertificateChain.leaf(
                "other.example", TestCertificateChain.keyPair(), intermediate);
        List<X509Certificate> chain = List.of(leaf, intermediate.certificate());
        TestCertificateChain.Authority previous = TestCertificateChain.root("Previous Root");
        KeyMaterialId identity = new KeyMaterialId(IDENTITY.alias(), 2);
        KeyMaterialId issuer = new KeyMaterialId(ROOT.alias(), 2);
        try (OrionKeyMaterial material = open(store)) {
            material.add("https", Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA, keyPair);
            material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA,
                    previous.certificate());
            assertThat(material.saveTrustAnchor(ROOT, root.certificate())).isEqualTo(issuer);
            assertThatThrownBy(() -> material.installCertificateChain(IDENTITY,
                    chain(List.of(wrongLeaf, intermediate.certificate()), Optional.of(issuer))))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("public key");
            assertThat(material.revision()).isEqualTo("4");
            assertThat(material.inventory()).containsExactlyInAnyOrder(IDENTITY, issuer);

            assertThat(material.saveTrustAnchor(ROOT, root.certificate())).isEqualTo(issuer);
            assertThat(material.revision()).isEqualTo("4");
            assertThat(material.installCertificateChain(IDENTITY, chain(chain, Optional.of(issuer))))
                    .isEqualTo(identity);
            assertThat(material.revision()).isEqualTo("5");
            assertThat(material.read(identity).issuedCertificateChain().orElseThrow())
                    .containsExactlyElementsOf(chain);
        }

        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.read(identity).certificateChain()).containsExactlyElementsOf(chain);
            assertThat(reloaded.read(issuer).trustedCertificate()).isEqualTo(root.certificate());
            assertThat(reloaded.createTlsContext(identity, Optional.of(issuer), List.of())
                    .getSocketFactory().getSupportedCipherSuites()).isNotEmpty();
        }
    }

    @Test
    void repeatedGenerationIsRejectedWithoutPublishingANewVersion() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        try (OrionKeyMaterial material = open(store)) {
            KeySpec spec = KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA,
                    2048);
            material.generate("signing", spec);
            String beforeRevision = revision(store);
            byte[] beforeBytes = read(store, beforeRevision);
            assertThatThrownBy(() -> material.generate("signing", spec))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already exists");
            assertThat(material.prepare(List.of(new KeyRequest(SIGNING, spec)))).containsExactly(SIGNING);
            assertThat(material.revision()).isEqualTo("2");
            assertThat(read(store)).isEqualTo(beforeBytes);
            assertThat(revision(store)).isEqualTo(beforeRevision);
        }
    }

    @Test
    void onlyOneConcurrentModificationCanApplyEvenForDifferentAliases() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialRepository repository = repository(store, runtime.events);
        try (OrionKeyMaterial material = OrionKeyMaterial.open(repository)) {
            KeyMaterialChange first = repository.change();
            KeyMaterialChange second = repository.change();
            first.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            second.generate("other", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            CyclicBarrier start = new CyclicBarrier(2);
            try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
                Future<Boolean> firstApplied = executor.submit(() -> applyTogether(first, start));
                Future<Boolean> secondApplied = executor.submit(() -> applyTogether(second, start));
                boolean firstWon = firstApplied.get(10, TimeUnit.SECONDS);
                boolean secondWon = secondApplied.get(10, TimeUnit.SECONDS);
                assertThat(firstWon).isNotEqualTo(secondWon);
                assertThat(material.contains(SIGNING)).isEqualTo(firstWon);
                assertThat(material.contains(OTHER)).isEqualTo(secondWon);
            }
            assertThat(material.revision()).isEqualTo("2");
            assertThat(revision(store)).isEqualTo("2");
            assertThat(material.inventory()).hasSize(1);
            assertThatThrownBy(first::commit).isInstanceOf(BlobStorageConflictException.class);
            assertThatThrownBy(second::commit).isInstanceOf(BlobStorageConflictException.class);
        }
        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.inventory()).hasSize(1);
            assertThat(reloaded.revision()).isEqualTo("2");
        }
    }

    @Test
    void rejectsAChangeStartedBeforeAnotherWriteAndReadsTheOlderRevision() throws Exception {
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events);
        KeyMaterialRepository repository = repository(source, runtime.events);
        try (OrionKeyMaterial material = OrionKeyMaterial.open(repository)) {
            String previous = material.revision();
            KeyMaterialChange pending = repository.change();
            pending.generate("other", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            material.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            assertThatThrownBy(() -> material.read(new VcRevision.Stored(previous), SIGNING))
                    .isInstanceOf(GeneralSecurityException.class);
            assertThat(material.read(new VcRevision.Stored(material.revision()),
                    SIGNING).id()).isEqualTo(SIGNING);
            assertThatThrownBy(pending::commit).isInstanceOf(BlobStorageConflictException.class);
            assertThat(material.revision()).isEqualTo(revision(source)).isNotEqualTo(previous);
            assertThat(material.contains(SIGNING)).isTrue();
            assertThat(material.contains(OTHER)).isFalse();
        }
    }

    @Test
    void usesTheSourceRevisionEvenWhenMaterialContentHasNotChanged() throws Exception {
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             KeyMaterialCodec codec = new KeyMaterialCodec(options)) {
            byte[] bytes = codec.encode(codec.create());
            try {
                write(source, null, bytes);
                write(source, revision(source), bytes);
            } finally {
                java.util.Arrays.fill(bytes, (byte) 0);
            }
        }
        try (OrionKeyMaterial material = open(source)) {
            assertThat(revision(source)).isEqualTo("3");
            assertThat(material.revision()).isEqualTo("3");
            material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            assertThat(material.revision()).isEqualTo("4");
            assertThat(revision(source)).isEqualTo("4");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void handlesSourceEventsDuringSuccessfulAndFailedWrites(boolean responseLost) throws Exception {
        OrionEventManager events = runtime.events;
        AtomicInteger notifications = new AtomicInteger();
        events.subscribe(KeyMaterialChanged.class, event -> notifications.incrementAndGet());
        events.onStart();
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events) {


            @Override
            protected VcRevision.Stored commitSnapshot(BlobStorageOperations operation,
                    VcChangeDescription description) throws IOException {
                VcRevision.Stored saved = super.commitSnapshot(operation, description);
                if (responseLost) throw new IOException("Write response lost");
                return saved;
            }
        };
        try (OrionKeyMaterial material = open(source, events)) {
            KeySpec spec = KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA,
                    2048);
            if (responseLost) {
                assertThatThrownBy(() -> material.generate("signing", spec))
                        .isInstanceOf(java.io.IOException.class).hasMessage("Write response lost");
                assertThatThrownBy(material::revision)
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
            } else {
                material.generate("signing", spec);
                assertThat(material.revision()).isEqualTo("2");
                assertThat(material.contains(SIGNING)).isTrue();
            }
            events.awaitIdle();
            assertThat(notifications).hasValue(responseLost ? 0 : 1);
        } finally {
            events.onStop();
        }
        try (OrionKeyMaterial reopened = open(source)) {
            assertThat(reopened.contains(SIGNING)).isTrue();
            assertThat(reopened.revision()).isEqualTo("2");
        }
    }

    @Test
    void rejectsAnOutdatedOwnerWithoutOverwritingTheStoredWinner() throws Exception {
        TestBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialRepository secondRepository = repository(store.anotherOwner(), runtime.events);
        try (OrionKeyMaterial first = open(store);
             OrionKeyMaterial second = OrionKeyMaterial.open(secondRepository)) {
            KeyMaterialChange loser = secondRepository.change();
            loser.generate("other", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            first.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            String beforeRevision = revision(store);
            byte[] beforeBytes = read(store, beforeRevision);

            assertThatThrownBy(loser::commit).isInstanceOf(BlobStorageConflictException.class);
            assertThat(second.contains(OTHER)).isFalse();
            second.reload(beforeRevision);
            assertThat(second.contains(SIGNING)).isTrue();
            assertThat(first.contains(SIGNING)).isTrue();
            assertThat(read(store)).isEqualTo(beforeBytes);
            assertThat(revision(store)).isEqualTo(beforeRevision);
        }
        try (OrionKeyMaterial reloaded = open(store.anotherOwner())) {
            assertThat(reloaded.contains(SIGNING)).isTrue();
            assertThat(reloaded.contains(OTHER)).isFalse();
            assertThat(reloaded.revision()).isEqualTo("2");
        }
    }

    @Test
    void deletionAppendsVersionsAndKeepsOldCertificatesAfterReload() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        X509Certificate original = TestCertificateChain.root("Original root").certificate();
        X509Certificate replacement = TestCertificateChain.root("Replacement root").certificate();
        byte[] publicKey;
        try (OrionKeyMaterial material = open(store)) {
            material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            material.add("root", Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA, original);
            publicKey = material.read(SIGNING).publicKey().getEncoded();
            material.rotate(ROOT, replacement);
            assertThat(material.read(new KeyMaterialId(ROOT.alias(),
                    2)).trustedCertificate()).isEqualTo(replacement);
            assertThat(material.revision()).isEqualTo("4");

            material.write(change -> {
                change.delete(SIGNING.alias());
                change.delete(ROOT.alias());
                return null;
            });

            assertThat(material.revision()).isEqualTo("5");
            assertThat(material.contains(SIGNING)).isFalse();
            assertThat(material.contains(ROOT)).isFalse();
            assertThat(material.inventory()).isEmpty();

            assertThatThrownBy(() -> material.sign(SIGNING, new byte[]{1}))
                    .isInstanceOf(GeneralSecurityException.class);
        }
        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.revision()).isEqualTo("5");
            assertThat(reloaded.contains(SIGNING)).isFalse();
            assertThat(reloaded.contains(ROOT)).isFalse();
            assertThat(reloaded.inventory()).isEmpty();
            assertThatThrownBy(() -> reloaded.read(ROOT))
                    .isInstanceOf(GeneralSecurityException.class);
        }

        KeyStore history = KeyStore.getInstance("PKCS12");
        history.load(new ByteArrayInputStream(read(store)),
                KeyMaterialTestConstants.password());
        assertThat(history.size()).isEqualTo(6);
        assertThat(history.getCertificate("signing").getPublicKey().getEncoded()).isEqualTo(publicKey);
        assertThat(history.getCertificate("root")).isEqualTo(original);
        List<Certificate> certificates = new ArrayList<>();
        for (String alias : Collections.list(history.aliases())) {
            certificates.add(history.getCertificate(alias));
        }
        assertThat(certificates).contains(original, replacement);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedSaveClosesTheOwnerAndReopensOnlyDurableChanges(boolean committed) throws Exception {
        FailingStore store = new FailingStore(committed);
        try (OrionKeyMaterial material = open(store)) {
            material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            store.fail = true;

            assertThatThrownBy(() -> material.write(change -> {
                change.generate("other", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                        KeyMaterialAlgorithm.RSA, 2048));
                change.delete(SIGNING);
                return null;
            })).isInstanceOf(java.io.IOException.class).hasMessage("save failed");
            assertThatThrownBy(() -> material.contains(SIGNING)).isInstanceOf(IllegalStateException.class);
        }
        store.fail = false;
        String durableRevision = revision(store);
        byte[] durableBytes = read(store, durableRevision);
        try (OrionKeyMaterial reloaded = open(store)) {
            assertThat(reloaded.revision()).isEqualTo(committed ? "3" : "2");
            assertThat(reloaded.contains(SIGNING)).isEqualTo(!committed);
            assertThat(reloaded.contains(OTHER)).isEqualTo(committed);
            KeyMaterialId available = committed ? OTHER : SIGNING;
            byte[] payload = new byte[]{1};
            assertThat(reloaded.verify(available, payload, reloaded.sign(available, payload))).isTrue();
            assertThat(read(store)).isEqualTo(durableBytes);
            assertThat(revision(store)).isEqualTo(durableRevision);
        }
    }

    @Test
    void rejectsMetadataMismatchWithoutChangingExistingKeys() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        try (OrionKeyMaterial material = open(store)) {
            material.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            String beforeRevision = revision(store);
            byte[] beforeBytes = read(store, beforeRevision);
            KeyMaterialId otherPurpose = new KeyMaterialId("signing", 1);
            assertThatThrownBy(() -> material.prepare(List.of(new KeyRequest(SIGNING,
                    KeySpec.of(Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA, 2048)))))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("purpose");
            assertThatThrownBy(() -> material.require(otherPurpose,
                    Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA))
                    .isInstanceOf(GeneralSecurityException.class).hasMessageContaining("purpose");

            assertThat(material.revision()).isEqualTo("2");
            assertThat(material.contains(SIGNING)).isTrue();
            assertThat(read(store)).isEqualTo(beforeBytes);
            assertThat(revision(store)).isEqualTo(beforeRevision);
        }
    }

    @Test
    void reloadsTheRequestedRevisionAndInvalidatesPreparedModifications() throws Exception {
        TestBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialId secret = new KeyMaterialId("wrapping", 1);
        X509Certificate root = TestCertificateChain.root("Reload root").certificate();
        List<KeyMaterialChanged> changes = new ArrayList<>();
        OrionEventManager events = new OrionEventManager();
        events.subscribe(KeyMaterialChanged.class, changes::add);
        events.onStart();
        KeyMaterialRepository readerRepository = repository(store, events);
        try (OrionKeyMaterial reader = OrionKeyMaterial.open(readerRepository);
             OrionKeyMaterial writer = open(store.anotherOwner())) {
            writer.write(change -> {
                change.generate("signing", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                        KeyMaterialAlgorithm.RSA, 2048));
                change.generate("wrapping", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                        KeyMaterialAlgorithm.AES, 256));
                return change.trustAnchor(ROOT, root);
            });
            reader.reload(revision(store));
            KeyMaterialChange stale = readerRepository.change();
            stale.generate("stale", KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048));
            {
                writer.generate("other", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                        KeyMaterialAlgorithm.RSA, 2048));
                String added = revision(store);
                writer.delete(OTHER);
                String deleted = revision(store);
                reader.reload(added);
                assertThat(reader.contains(OTHER)).isTrue();
                assertThat(reader.revision()).isEqualTo("3");
                assertThatThrownBy(stale::commit)
                        .isInstanceOf(BlobStorageConflictException.class);
                reader.reload(deleted);
                assertThat(reader.contains(OTHER)).isFalse();
                assertThat(reader.contains(SIGNING)).isTrue();
                assertThat(reader.contains(secret)).isTrue();
                assertThat(reader.contains(ROOT)).isTrue();
                assertThat(reader.revision()).isEqualTo("4");
                reader.reload(deleted);
                events.awaitIdle();
                assertThat(changes).extracting(KeyMaterialChanged::resources)
                        .containsExactly(Set.of("signing", "wrapping", "root"), Set.of("other"), Set.of("other"));
                assertThatThrownBy(() -> reader.reload(added)).isInstanceOf(GeneralSecurityException.class);
                assertThat(reader.revision()).isEqualTo("4");
                reader.generate("after-reload", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                        KeyMaterialAlgorithm.RSA, 2048));
                assertThat(reader.revision()).isEqualTo("5");
            }
        } finally {
            events.onStop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainsWorkingKeysWhenAnExternalRevisionIsCorruptOrReplacesHistory(boolean corrupt) throws Exception {
        TestBlobStorage store = new TestBlobStorage(runtime.events);
        OrionEventManager events = new OrionEventManager();
        List<Set<String>> changes = new ArrayList<>();
        try (OrionKeyMaterial reader = open(store, events)) {
            reader.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                    KeyMaterialAlgorithm.RSA, 2048));
            byte[] payload = new byte[]{1, 2, 3};
            byte[] signature = reader.sign(SIGNING, payload);
            byte[] replacement;
            InMemoryBlobStorage otherStore = new TestBlobStorage(runtime.events);
            try (OrionKeyMaterial other = open(otherStore)) {
                other.generate("signing", KeySpec.of(Set.of((KeyMaterialPurpose.SERVER_SIGNING)),
                        KeyMaterialAlgorithm.RSA, 2048));
                replacement = read(otherStore);
            }
            InMemoryBlobStorage recovery = new InMemoryBlobStorage(read(store), false, runtime.events);
            try (OrionKeyMaterial writer = open(recovery)) {
                writer.generate("wrapping", KeySpec.of(Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER),
                        KeyMaterialAlgorithm.AES, 256));
            }
            events.subscribe(KeyMaterialChanged.class, event -> changes.add(event.resources()));
            events.onStart();
            String revision = write(store, revision(store),
                    corrupt ? new byte[]{1, 2, 3} : replacement);
            assertThatThrownBy(() -> reader.reload(revision)).isInstanceOfAny(
                    IOException.class, GeneralSecurityException.class);
            assertThat(reader.revision()).isEqualTo("2");
            assertThat(reader.verify(SIGNING, payload, signature)).isTrue();
            assertThatThrownBy(() -> reader.delete(SIGNING)).isInstanceOf(BlobStorageConflictException.class);
            assertThat(reader.verify(SIGNING, payload, signature)).isTrue();
            String restored = write(store, revision, read(recovery));
            reader.reload(restored);
            reader.reload(restored);
            events.awaitIdle();
            assertThat(reader.revision()).isEqualTo(restored);
            assertThat(reader.verify(SIGNING, payload, signature)).isTrue();
            assertThat(changes).containsExactly(Set.of("wrapping"));
        } finally {
            events.onStop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void closesItsStoreOnCloseOrWhenLoadingFails(boolean invalidMaterial) throws Exception {
        AtomicInteger closes = new AtomicInteger();
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events) {
            @Override
            public void close() {
                closes.incrementAndGet();
            }
        };
        if (invalidMaterial) write(store, null, new byte[]{1, 2, 3});
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password())) {
            if (invalidMaterial) {
                assertThatThrownBy(() -> OrionKeyMaterial.open(new KeyMaterialRepository(
                        store,
                        new KeyMaterialCodec(options),
                        runtime.events)))
                        .isInstanceOfAny(IOException.class, GeneralSecurityException.class);
            } else {
                OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                        store,
                        new KeyMaterialCodec(options),
                        runtime.events));
                material.close();
                material.close();
            }
        }
        assertThat(closes).hasValue(1);
    }

    @Test
    void remainsClosedWhenStoreCleanupFails() throws Exception {
        AtomicInteger closes = new AtomicInteger();
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events) {
            @Override
            public void close() {
                closes.incrementAndGet();
                throw new IllegalStateException("Store cleanup failed");
            }
        };
        OrionKeyMaterial material = open(store);

        assertThatThrownBy(material::close)
                .isInstanceOf(IllegalStateException.class).hasMessage("Store cleanup failed");
        assertThatThrownBy(material::revision)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
        assertThatThrownBy(() -> material.generate("signing",
                KeySpec.of(Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                KeyMaterialAlgorithm.RSA,
                        2048))).isInstanceOf(IllegalStateException.class).hasMessageContaining("closed");
        material.close();
        assertThat(closes).hasValue(1);
    }



    private static boolean applyTogether(KeyMaterialChange change, CyclicBarrier start)
            throws Exception {
        start.await(10, TimeUnit.SECONDS);
        try {
            change.commit();
            return true;
        } catch (BlobStorageConflictException conflict) {
            return false;
        }
    }



    private static KeySpec.Chain chain(List<X509Certificate> certificates, Optional<KeyMaterialId> issuer)
            throws GeneralSecurityException {
        return KeySpec.builder().chain(certificates).issuer(issuer).buildChain();
    }

    private OrionKeyMaterial open(BlobStorage store) throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password())) {
            return OrionKeyMaterial.open(new KeyMaterialRepository(
                    store,
                    new KeyMaterialCodec(options),
                    runtime.events));
        }
    }

    private static OrionKeyMaterial open(BlobStorage store, OrionEventManager events)
            throws Exception {
        return OrionKeyMaterial.open(repository(store, events));
    }

    private static KeyMaterialRepository repository(BlobStorage store, OrionEventManager events)
            throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password())) {
            return new KeyMaterialRepository(store, new KeyMaterialCodec(options), events);
        }
    }

    private final class FailingStore extends TestBlobStorage {
        private final boolean committed;
        private boolean fail;

        private FailingStore(boolean committed) {
            super(runtime.events);
            this.committed = committed;
        }

        @Override
        protected VcRevision.Stored commitSnapshot(BlobStorageOperations operation,
                    VcChangeDescription description) throws IOException {
            if (fail) {
                if (committed) super.commitSnapshot(operation, description);
                throw new IOException("save failed");
            }
            return super.commitSnapshot(operation, description);
        }
    }
}
