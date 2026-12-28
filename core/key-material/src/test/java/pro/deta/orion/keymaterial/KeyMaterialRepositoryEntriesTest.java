package pro.deta.orion.keymaterial;

import pro.deta.orion.keymaterial.KeyMaterialTestRuntime.TestBlobStorage;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;

import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.read;
import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.write;
import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.revision;

import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.storage.BlobStorageConflictException;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.storage.LocalBlobStorage;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PKCS12Attribute;
import java.security.GeneralSecurityException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KeyMaterialRepositoryEntriesTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final KeyMaterialTestRuntime runtime = new KeyMaterialTestRuntime();

    @TempDir
    private Path tempDir;

    @Test
    void readsCommittedMaterialWhileAnotherKeyIsBeingPrepared() throws Exception {
        InMemoryBlobStorage source = new TestBlobStorage(runtime.events);
        KeyMaterialId signing = new KeyMaterialId("existing", 1);
        KeyMaterialId cipher = new KeyMaterialId("cipher", 1);
        KeyMaterialId trust = new KeyMaterialId("root", 1);
        X509Certificate root = TestCertificateChain.root("Read concurrency root").certificate();
        KeyPair pair;
        try (KeyMaterialOptions options = options();
             KeyMaterialRepository seed = new KeyMaterialRepository(
                     source, new KeyMaterialCodec(options), runtime.events)) {
            KeyMaterialOperation modification = seed.open(new VcRevision.Stored(seed.revision()));
            modification.material(("existing"), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA))
                    .generate(2048);
            modification.material(("cipher"), Set.of((KeyMaterialPurpose.CONFIGURATION_CIPHER)), (KeyMaterialAlgorithm.AES))
                    .generate(256);
            modification.material(("root"), Set.of((KeyMaterialPurpose.TRUST_ANCHOR)), (KeyMaterialAlgorithm.RSA))
                    .trustedCertificate(root);
            modification.commit(VcChangeDescription.EMPTY);
            pair = seed.read(signing).keyPair();
        }

        CountDownLatch preparationStarted = new CountDownLatch(1);
        CountDownLatch releasePreparation = new CountDownLatch(1);
        KeyMaterialStorageCertificateFactory factory = new KeyMaterialStorageCertificateFactory() {
            @Override
            X509Certificate create(String alias, String purpose, KeyMaterialAlgorithm algorithm,
                    KeyPair keyPair) throws GeneralSecurityException {
                preparationStarted.countDown();
                try {
                    if (!releasePreparation.await(10, TimeUnit.SECONDS)) {
                        throw new GeneralSecurityException("Preparation was not released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new GeneralSecurityException("Preparation interrupted", interrupted);
                }
                return super.create(alias, purpose, algorithm, keyPair);
            }
        };
        try (KeyMaterialOptions options = options();
             KeyMaterialRepository service = new KeyMaterialRepository(
                     source, new KeyMaterialCodec(options), runtime.events, factory);
             ExecutorService executor = Executors.newFixedThreadPool(2)) {
            KeyMaterialId prepared = new KeyMaterialId("prepared", 1);
            Future<?> preparation = executor.submit(() -> {
                KeyMaterialOperation modification = service.open(new VcRevision.Stored(service.revision()));
                try {
                    modification.material("prepared",
                            Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA).keyPair(pair);
                    modification.commit(VcChangeDescription.EMPTY);
                } finally {
                    modification.close();
                }
                return null;
            });
            try {
                assertThat(preparationStarted.await(5, TimeUnit.SECONDS)).isTrue();
                Future<?> reads = executor.submit(() -> {
                    assertThat(service.revision()).isEqualTo("2");
                    assertThat(service.containsAlias(signing.alias(), Set.of((KeyMaterialPurpose.SERVER_SIGNING)))).isTrue();
                    assertThat(service.read(signing).keyPair().getPublic()).isEqualTo(pair.getPublic());
                    assertThat(service.read(signing).keyPair().getPrivate().getEncoded())
                            .isEqualTo(pair.getPrivate().getEncoded());
                    assertThat(service.read(signing).certificateChain()
                            .toArray(Certificate[]::new)).hasSize(1);
                    assertThat(service.read(trust).trustedCertificate()).isEqualTo(root);
                    service.validateExisting(signing, Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA));

                    assertThat(((KeyStore.SecretKeyEntry) service.read(cipher).content())
                            .getSecretKey().getAlgorithm()).isEqualTo("AES");
                    assertThat(service.read(signing).id().alias()).isEqualTo(signing.alias());
                    assertThat(service.inventory()).extracting(KeyMaterialId::alias)
                            .containsExactlyInAnyOrder(signing.alias(), cipher.alias(), trust.alias());
                    assertThat(service.containsAlias(prepared.alias(), Set.of())).isFalse();
                    return null;
                });
                reads.get(3, TimeUnit.SECONDS);
            } finally {
                releasePreparation.countDown();
            }
            preparation.get(5, TimeUnit.SECONDS);
            assertThat(service.revision()).isEqualTo("3");
            assertThat(service.containsAlias(prepared.alias(), Set.of())).isTrue();
        }
    }

    @Test
    void createsPkcs12InMemoryStoreAndReloadsPrivateKey() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);

        KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);
        KeyPair generated = generateKey(service, new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA), 2048);
        String savedVersion = revision(store);

        KeyMaterialRepository reloaded = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);
        KeyPair loaded =
                reloaded.read(new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS,
                1)).keyPair();
        Certificate[] chain =
                reloaded.read(new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS,
                1)).certificateChain().toArray(Certificate[]::new);

        assertThat(savedVersion).isNotBlank();
        assertThat(reloaded.containsAlias(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS, Set.of())).isTrue();
        assertThat(loaded.getPublic().getEncoded()).isEqualTo(generated.getPublic().getEncoded());
        assertThat(loaded.getPrivate().getAlgorithm()).isEqualTo(generated.getPrivate().getAlgorithm());
        assertThat(chain).hasSize(1);
        assertThat(chain[0]).isInstanceOf(X509Certificate.class);

        X509Certificate storageCertificate = (X509Certificate) chain[0];
        assertThat(storageCertificate.getBasicConstraints()).isEqualTo(-1);
        assertThat(storageCertificate.getSubjectX500Principal().getName())
                .contains(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS);
        storageCertificate.verify(loaded.getPublic());
    }

    @Test
    void localPkcs12StoreCanBeOpenedWithJavaKeyStore() throws Exception {
        Path keyStorePath = tempDir.resolve(KeyMaterialTestConstants.KEY_STORE_FILE_NAME);
        java.nio.file.Files.write(keyStorePath, KeyMaterialTestRuntime.emptyContent());
        if (java.nio.file.Files.getFileStore(keyStorePath).supportsFileAttributeView("posix")) {
            java.nio.file.Files.setPosixFilePermissions(keyStorePath,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
        LocalBlobStorage store = new LocalBlobStorage(keyStorePath, runtime.events);

        KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);
        generateKey(service, new KeyMaterialId(KeyMaterialTestConstants.SSH_HOST_RSA_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.SSH_HOST)), (KeyMaterialAlgorithm.RSA), 2048);

        KeyStore keyStore = KeyStore.getInstance(KeyMaterialConstants.DEFAULT_KEY_STORE_TYPE);
        try (InputStream input = Files.newInputStream(keyStorePath)) {
            keyStore.load(input, KeyMaterialTestConstants.password());
        }

        assertThat(Files.size(keyStorePath)).isGreaterThan(0);
        assertThat(keyStore.containsAlias(KeyMaterialTestConstants.SSH_HOST_RSA_2026_05_ALIAS)).isTrue();
        assertThat(keyStore.getCertificateChain(
                KeyMaterialTestConstants.SSH_HOST_RSA_2026_05_ALIAS)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void editsTheAcceptedLocalFileAfterAnExternalReplacementWithoutOverwritingIt(boolean removed)
            throws Exception {
        Path keyStorePath = tempDir.resolve(KeyMaterialTestConstants.KEY_STORE_FILE_NAME);
        Files.write(keyStorePath, KeyMaterialTestRuntime.emptyContent());
        if (Files.getFileStore(keyStorePath).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(keyStorePath,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
        LocalBlobStorage store = new LocalBlobStorage(keyStorePath, runtime.events);
        byte[] replacement = {1, 2, 3};
        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store, new KeyMaterialCodec(options()), runtime.events)) {
            generateKey(service, new KeyMaterialId("signing", 1), Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                    KeyMaterialAlgorithm.RSA, 2048);
            if (removed) {
                Files.delete(keyStorePath);
            } else {
                Files.write(keyStorePath, replacement);
            }
            try (KeyMaterialOperation modification = service.open(new VcRevision.Latest())) {
                assertThat(modification.contains("signing")).isTrue();
                modification.material("other", Set.of(KeyMaterialPurpose.SERVER_SIGNING),
                        KeyMaterialAlgorithm.RSA).generate(2048);
                assertThatThrownBy(() -> modification.commit(VcChangeDescription.EMPTY))
                        .isInstanceOf(BlobStorageConflictException.class);
            }
            if (removed) {
                assertThat(keyStorePath).doesNotExist();
            } else {
                assertThat(Files.readAllBytes(keyStorePath)).isEqualTo(replacement);
            }
            assertThat(service.containsAlias("signing", Set.of(KeyMaterialPurpose.SERVER_SIGNING))).isTrue();
        }
    }

    @Test
    void trustedCertificatesRoundTripSeparatelyFromPrivateKeyEntries() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);
        generateKey(service, new KeyMaterialId(KeyMaterialTestConstants.ORION_CA_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.CERTIFICATE_AUTHORITY)), (KeyMaterialAlgorithm.RSA), 2048);
        X509Certificate storageCertificate =
                (X509Certificate) service
                .read(new KeyMaterialId(KeyMaterialTestConstants.ORION_CA_2026_05_ALIAS,
                1)).certificateChain().toArray(Certificate[]::new)[0];
        X509Certificate issuerCertificate = TestCertificateChain.root("Public Root").certificate();
        KeyMaterialId descriptor = new KeyMaterialId(KeyMaterialTestConstants.ORION_CA_CERT_2026_05_ALIAS, 1);

        assertThatThrownBy(() -> trustCertificate(service, descriptor, storageCertificate))
                .hasMessageContaining("certificate authority");
        trustCertificate(service, descriptor, issuerCertificate);

        KeyMaterialRepository reloaded = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);
        KeyMaterialEntry entry = reloaded.read(descriptor);
        X509Certificate trustedCertificate = entry.trustedCertificate();

        assertThat(trustedCertificate.getEncoded()).isEqualTo(issuerCertificate.getEncoded());
        assertThatThrownBy(entry::keyPair)
                .isInstanceOf(GeneralSecurityException.class)
                .hasMessageContaining("Private key not found");
    }

    @Test
    void validatesTypedTrustedCertificateMetadataAndEntryType() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialId original = new KeyMaterialId("public-root-v1", 1);
        KeyMaterialId privateEntry = new KeyMaterialId("private-entry-v1", 1);
        TestCertificateChain.Authority root = TestCertificateChain.root("Public Root");
        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events)) {
            trustCertificate(service, original, root.certificate());
            generateKey(service, privateEntry, Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
        }

        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events)) {
            KeyMaterialId wrongVersion = new KeyMaterialId((original.alias()), 2);
            KeyMaterialId wrongAlgorithm = new KeyMaterialId(original.alias(), original.version());
            KeyMaterialId wrongEntryType = new KeyMaterialId((privateEntry.alias()), 1);

            assertThatThrownBy(() -> service.validateExisting(wrongVersion, Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA))
                    .hasMessageContaining("version");
            assertThatThrownBy(() -> service.validateExisting(wrongAlgorithm, Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.EC))
                    .hasMessageContaining("algorithm");
            assertThatThrownBy(() -> service.validateExisting(wrongEntryType, Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA))
                    .hasMessageContaining("entry type");
        }
    }

    @Test
    void discoversTypedPrivateKeysByPurpose() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);

        KeyMaterialId rsa = new KeyMaterialId("ssh-host-z-rsa-v1", 1);
        KeyMaterialId ec = new KeyMaterialId("ssh-host-a-ec-v1", 1);
        KeyMaterialId signing = new KeyMaterialId("server-signing-v1", 1);
        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events)) {
            generateKey(service, rsa, Set.of((KeyMaterialPurpose.SSH_HOST)), (KeyMaterialAlgorithm.RSA), 2048);
            generateKey(service, ec, Set.of((KeyMaterialPurpose.SSH_HOST)), (KeyMaterialAlgorithm.EC), 256);
            generateKey(service, signing, Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA), 2048);
        }

        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events)) {
            assertThat(service.inventory()).containsExactly(signing, ec, rsa);
            assertThat(service.containsAlias(rsa.alias(), Set.of(KeyMaterialPurpose.SSH_HOST))).isTrue();
            assertThat(service.containsAlias(ec.alias(), Set.of(KeyMaterialPurpose.SSH_HOST))).isTrue();
            assertThat(service.containsAlias(signing.alias(), Set.of(KeyMaterialPurpose.SSH_HOST))).isFalse();
            assertThat(service.containsAlias(signing.alias(), Set.of(KeyMaterialPurpose.SERVER_SIGNING))).isTrue();
            assertThat(service.read(rsa).keyPair().getPrivate().getAlgorithm()).isEqualTo("RSA");
            assertThat(service.read(ec).keyPair().getPrivate().getAlgorithm()).isEqualTo("EC");
            assertThat(service.read(signing).keyPair().getPrivate().getAlgorithm()).isEqualTo("RSA");
        }
    }

    @Test
    void inventoriesTypedMaterialIdsAndReadsTheirContent() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);

        KeyMaterialId identity = new KeyMaterialId("tls-identity-v1", 1);
        KeyMaterialId cipher = new KeyMaterialId("configuration-v1", 1);
        KeyMaterialId trust = new KeyMaterialId("issuer-v1", 1);
        TestCertificateChain.Authority issuer = TestCertificateChain.root("Public Root");
        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events)) {
            KeyPair keyPair = generateKey(service, identity, Set.of((KeyMaterialPurpose.TLS_IDENTITY)), (KeyMaterialAlgorithm.RSA), 2048);
            KeyMaterialOperation modification = service.open(new VcRevision.Stored(service.revision()));
            try {
                modification.material(("configuration-v1"),
                        Set.of((KeyMaterialPurpose.CONFIGURATION_CIPHER)), (KeyMaterialAlgorithm.AES))
                        .generate(256);
                modification.material(("issuer-v1"), Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA)
                        .trustedCertificate(issuer.certificate());
                modification.material(identity)
                        .certificateChain(List.of(TestCertificateChain.leaf("orion.test", keyPair, issuer)), Optional.of(trust));
                modification.commit(VcChangeDescription.EMPTY);
            } finally {
                modification.close();
            }
        }

        try (KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events)) {
            List<KeyMaterialId> entries = service.inventory();
            assertThat(entries).extracting(KeyMaterialId::alias)
                    .containsExactly("configuration-v1", "issuer-v1", "tls-identity-v1");
            assertThat(service.read(entries.get(0)).content()).isInstanceOf(KeyStore.SecretKeyEntry.class);
            assertThat(service.read(entries.get(1)).content())
                    .isInstanceOf(KeyStore.TrustedCertificateEntry.class);
            assertThat(service.read(entries.get(2)).certificateChain()).hasSize(1);
            assertThat(service.read(entries.get(2)).certificateChain().getFirst()
                    .getSubjectX500Principal().getName())
                    .contains("orion.test");

        }
    }

    @Test
    void inventoryRejectsAnAlgorithmThatDoesNotMatchTheKey() throws Exception {
        TestCertificateChain.Authority issuer = TestCertificateChain.root("Mismatched metadata");
        KeyStore.PrivateKeyEntry entry = new KeyStore.PrivateKeyEntry(
                issuer.keyPair().getPrivate(), new Certificate[]{issuer.certificate()},
                Set.of(new PKCS12Attribute("2.25.260349814076539099691640886169327825428", "SSH_HOST;EC")));
        KeyMaterialRepository store = new KeyMaterialRepository(
                new TestBlobStorage(runtime.events), new KeyMaterialCodec(options()), runtime.events);
        try (KeyMaterialRepository service = store) {
            try (KeyMaterialOperation operation = store.open(new VcRevision.Latest())) {
                operation.add("mismatched", entry);
                operation.commit(VcChangeDescription.EMPTY);
            }

            assertThatThrownBy(() -> service.inventory())
                    .isInstanceOf(GeneralSecurityException.class)
                    .hasMessageContaining("algorithm does not match");

        }
    }

    @Test
    void refusesPrivateKeyWhenCertificateChainHasDifferentPublicKey() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);

        KeyPair signingKey = generateKey(service, new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA), 2048);
        generateKey(service, new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_06_ALIAS, 1), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA), 2048);
        Certificate[] mismatchedChain =
                service.read(new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_06_ALIAS,
                1)).certificateChain().toArray(Certificate[]::new);
        KeyMaterialId descriptor = new KeyMaterialId(KeyMaterialTestConstants.BAD_SERVER_SIGNING_ALIAS, 1);

        KeyMaterialOperation modification = service.open(new VcRevision.Stored(service.revision()));
        try {
            modification.material(KeyMaterialTestConstants.BAD_SERVER_SIGNING_ALIAS,
                    Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA)
                    .keyPair(signingKey);
            assertThatThrownBy(() -> modification.material(
                    descriptor).certificateChain(List.of(mismatchedChain), Optional.empty()))
                    .isInstanceOf(Exception.class)
                    .hasMessageContaining("public key does not match");
        } finally {
            modification.close();
        }
    }

    @Test
    void detectsConflictingStoreUpdates() throws Exception {
        TestBlobStorage store = new TestBlobStorage(runtime.events);

        KeyMaterialRepository initial = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(options()),
                runtime.events);
        generateKey(initial, new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA), 2048);

        KeyMaterialRepository first = new KeyMaterialRepository(
                store.anotherOwner(),
                new KeyMaterialCodec(options()),
                runtime.events);
        KeyMaterialRepository second = new KeyMaterialRepository(
                store.anotherOwner(),
                new KeyMaterialCodec(options()),
                runtime.events);

        generateKey(second, new KeyMaterialId(KeyMaterialTestConstants.SSH_HOST_RSA_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.SSH_HOST)), (KeyMaterialAlgorithm.RSA), 2048);

        KeyMaterialOperation modification = first.open(new VcRevision.Stored(first.revision()));
        try {
            modification.material(("acme-account"), Set.of((KeyMaterialPurpose.ACME_ACCOUNT)), (KeyMaterialAlgorithm.RSA))
                    .generate(2048);
            assertThatThrownBy(() -> modification.commit(VcChangeDescription.EMPTY))
                    .isInstanceOf(BlobStorageConflictException.class)
                    .hasMessageContaining("changed before apply");
        } finally {
            modification.close();
        }
    }

    @Test
    void loadsPkcs12BytesFromReadOnlyStore() throws Exception {
        InMemoryBlobStorage writableStore = new TestBlobStorage(runtime.events);
        KeyMaterialRepository writable = new KeyMaterialRepository(
                writableStore,
                new KeyMaterialCodec(options()),
                runtime.events);
        generateKey(writable, new KeyMaterialId(KeyMaterialTestConstants.HTTPS_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.TLS_IDENTITY)), (KeyMaterialAlgorithm.RSA), 2048);

        byte[] pkcs12Bytes = read(writableStore);
        BlobStorage readOnlyStore = new InMemoryBlobStorage(pkcs12Bytes, true, runtime.events);
        KeyMaterialRepository readOnly = new KeyMaterialRepository(
                readOnlyStore,
                new KeyMaterialCodec(options()),
                runtime.events);

        assertThat(readOnly.containsAlias(KeyMaterialTestConstants.HTTPS_2026_05_ALIAS, Set.of())).isTrue();
        assertThat(readOnly.read(new KeyMaterialId(KeyMaterialTestConstants.HTTPS_2026_05_ALIAS,
                1)).certificateChain().toArray(Certificate[]::new)).hasSize(1);
    }

    @Test
    void serviceOwnsAndClearsItsPasswordLifecycle() throws Exception {
        InMemoryBlobStorage store = new TestBlobStorage(runtime.events);
        KeyMaterialOptions callerOptions = options();
        KeyMaterialRepository service = new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(callerOptions),
                runtime.events);

        try {
            callerOptions.close();
            generateKey(service, new KeyMaterialId(KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS, 1), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), (KeyMaterialAlgorithm.RSA), 2048);

            service.close();

            assertThatThrownBy(callerOptions::password)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
            assertThatThrownBy(() -> service.containsAlias(
                    KeyMaterialTestConstants.SERVER_SIGNING_2026_05_ALIAS, Set.of()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closed");
        } finally {
            service.close();
            callerOptions.close();
        }
    }

    @Test
    void corruptExistingStoreIsNeverReplaced() throws Exception {
        Path keyStorePath = tempDir.resolve(KeyMaterialTestConstants.KEY_STORE_FILE_NAME);
        java.nio.file.Files.write(keyStorePath, KeyMaterialTestRuntime.emptyContent());
        if (java.nio.file.Files.getFileStore(keyStorePath).supportsFileAttributeView("posix")) {
            java.nio.file.Files.setPosixFilePermissions(keyStorePath,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
        LocalBlobStorage store = new LocalBlobStorage(keyStorePath, runtime.events);
        byte[] corruptBytes = "not-a-pkcs12-store".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String corruptVersion = write(store, null, corruptBytes);

        try (KeyMaterialOptions options = options()) {
            assertThatThrownBy(() -> new KeyMaterialRepository(
                    store,
                    new KeyMaterialCodec(options),
                    runtime.events))
                    .isInstanceOf(java.io.IOException.class);
        }

        String afterFailureRevision = revision(store);

        byte[] afterFailureBytes = read(store, afterFailureRevision);
        assertThat(afterFailureRevision).isEqualTo(corruptVersion);
        assertThat(afterFailureBytes).isEqualTo(corruptBytes);
    }

    private static KeyPair generateKey(KeyMaterialRepository service, KeyMaterialId descriptor, Set<KeyMaterialPurpose> purposes,
            KeyMaterialAlgorithm algorithm, int keySize) throws Exception {
        KeyMaterialOperation modification = service.open(new VcRevision.Stored(service.revision()));
        try {
            modification.material(descriptor.alias(), purposes, algorithm).generate(keySize);
            modification.commit(VcChangeDescription.EMPTY);
            return service.read(descriptor).keyPair();
        } finally {
            modification.close();
        }
    }

    private static void trustCertificate(
            KeyMaterialRepository service, KeyMaterialId descriptor, X509Certificate certificate)
            throws Exception {
        KeyMaterialOperation modification = service.open(new VcRevision.Stored(service.revision()));
        try {
            modification.material(descriptor.alias(), Set.of(KeyMaterialPurpose.TRUST_ANCHOR),
                    KeyMaterialAlgorithm.RSA).trustedCertificate(certificate);
            modification.commit(VcChangeDescription.EMPTY);
        } finally {
            modification.close();
        }
    }

    private static KeyMaterialOptions options() {
        return KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
    }




}
