package pro.deta.orion;

import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.keymaterial.KeyMaterialOperation;

import pro.deta.orion.git.fileapi.GitBlobStorage;
import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.util.VcResourceModified;
import pro.deta.orion.util.VcRevision;
import pro.deta.orion.git.nativestorage.GitRef;
import pro.deta.orion.storage.BlobStorage.BlobStorageOperations;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.util.Subscription;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.util.VcModificationException;

import java.io.IOException;
import java.math.BigInteger;
import java.util.Date;
import java.time.Instant;
import java.security.cert.X509Certificate;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.acme.AcmeCertificateService;
import pro.deta.orion.config.BlobOrionConfigurationStorage;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.config.OrionConfigurationConcurrentUpdateException;
import pro.deta.orion.config.OrionConfigurationModification;
import pro.deta.orion.config.OrionDocumentRevision;
import pro.deta.orion.internal.ChangeMetadata;
import pro.deta.orion.acme.AcmeCertificateIssuer;
import pro.deta.orion.acme.AcmeCertificateIssueRequest;
import pro.deta.orion.acme.IssuedAcmeCertificate;
import pro.deta.orion.acme.AcmeHttpChallengeService;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.OrionHttpsConfiguration;
import pro.deta.orion.schema.orion.v2.OrionAcmeConfiguration;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.Optional;

import pro.deta.orion.util.VcChangeAuthor;

import pro.deta.orion.util.VcChangeDescription;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.git.fileapi.GitFile;
import pro.deta.orion.git.fileapi.GitFileEvents;
import pro.deta.orion.git.fileapi.GitFileChanged;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import java.util.Set;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import pro.deta.orion.storage.BlobStorageConflictException;
import pro.deta.orion.bootstrap.config.BootstrapSourceConfig;
import pro.deta.orion.util.Result;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitBlobStorageTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String REPOSITORY = "orion";
    private static final String REF = "refs/heads/main";
    private static final String MATERIAL_PATH = "material.p12";

    @TempDir
    private Path tempDir;

    @Test
    @org.junit.jupiter.api.Timeout(10)
    void concurrentConfigurationEditsActivateOnlyTheWinningAcl() throws Exception {
        ByteArrayOutputStream xml = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(new AccessControl()), xml);
        Fixture fixture = fixture(Map.of("orion.xml", xml.toByteArray()));
        try (BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(
                new GitBlobStorage(new GitFileEvents(new GitFile(fixture.provider(), REPOSITORY, REF, "orion.xml"))),
                testRuntime.events());
             ExecutorService executor = Executors.newFixedThreadPool(2)) {
            OrionConfigurationEditor editor = new OrionConfigurationEditor(
                    storage, OrionKeyMaterial.unavailable(), testRuntime.events());
            testRuntime.own(editor::onStop);
            editor.onStart();
            OrionDocumentRevision initial = editor.current();
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            for (String user : List.of("alpha", "beta")) {
                OrionConfigurationModification edit = editor.edit(initial, ChangeMetadata.EMPTY);
                edit.update(document -> OrionDocument.withAccessControl(new AccessControl(List.of(
                        new User(user, null, null, null, List.of(), List.of(), List.of())),
                        List.of(), List.of())));
                results.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        edit.apply();
                        return true;
                    } catch (OrionConfigurationConcurrentUpdateException conflict) {
                        return false;
                    }
                }));
            }
            try {
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                start.countDown();
            }
            assertThat(List.of(results.get(0).get(5, TimeUnit.SECONDS), results.get(1).get(5, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            testRuntime.awaitEvents();
            OrionDocument active = editor.current().result().valueOrFailure("active configuration");
            assertThat(active.system().accessControl().users()).singleElement()
                    .extracting(User::id).isIn("alpha", "beta");
            assertThat(active).isEqualTo(storage.load().result().valueOrFailure("stored configuration"));
            assertThat(editor.current().revision()).isEqualTo(storage.load().revision());
        }
    }

    @Test
    void subscribesOnlyToItsBlobAndStopsDeliveryAfterUnsubscribe() throws Exception {
        Fixture fixture = fixture(Map.of("orion.xml", bytes("<orion/>"), MATERIAL_PATH, bytes("material")));
        try (NativeGitRepositoryProvider provider = fixture.provider();
             GitBlobStorage configuration = new GitBlobStorage(
                     new GitFileEvents(new GitFile(provider, REPOSITORY, REF, "orion.xml")));
             GitBlobStorage material = fixture.store()) {
            List<VcResourceModified> changes = new CopyOnWriteArrayList<>();
            Subscription subscription = testRuntime.events().subscribe(VcResourceModified.class, event -> {
                if (configuration.id().equals(event.resourceId())) changes.add(event);
            });
            VcRevision previous = open(configuration).revision();
            VcRevision.Stored beforeConfiguration = save(material, open(material).revision(), bytes("other material"));
            testRuntime.awaitEvents();
            assertThat(changes).isEmpty();
            VcRevision.Stored saved = save(configuration, previous, bytes("<orion />"));
            testRuntime.awaitEvents();
            assertThat(changes).extracting(VcResourceModified::revision).containsExactly(saved);
            assertThat(changes.getFirst().oldRevision()).isEqualTo(beforeConfiguration);
            VcRevision.Stored next = save(configuration, saved, bytes("<next/>"));
            testRuntime.awaitEvents();
            assertThat(changes).extracting(VcResourceModified::revision).containsExactly(saved, next);
            assertThat(changes.getLast().oldRevision()).isEqualTo(saved);
            configuration.readBytes(next);
            VcRevision.Stored accepted = save(configuration, next, bytes("<accepted/>"));
            testRuntime.awaitEvents();
            assertThat(changes).extracting(VcResourceModified::revision).containsExactly(saved, next, accepted);
            assertThat(changes.getLast().oldRevision()).isEqualTo(next);
            save(material, open(material).revision(), bytes("updated material"));
            testRuntime.awaitEvents();
            assertThat(changes).extracting(VcResourceModified::revision).containsExactly(saved, next, accepted);
            subscription.close();
            save(configuration, open(configuration).revision(),
                    bytes("<closed/>"));
            testRuntime.awaitEvents();
            assertThat(changes).extracting(VcResourceModified::revision).containsExactly(saved, next, accepted);
        }
    }

    @Test
    void reportsNoOldRevisionWhenCreatingANewBranch() throws Exception {
        Fixture fixture = fixture(Map.of("orion.xml", bytes("<orion/>")));
        try (NativeGitRepositoryProvider provider = fixture.provider();
             GitBlobStorage storage = new GitBlobStorage(new GitFileEvents(
                     new GitFile(provider, REPOSITORY, "refs/heads/new", "orion.xml")))) {
            List<VcResourceModified> changes = new CopyOnWriteArrayList<>();
            Subscription subscription = testRuntime.events().subscribe(VcResourceModified.class, event -> {
                if (storage.id().equals(event.resourceId())) changes.add(event);
            });
            try {
                VcRevision.Stored saved = new VcRevision.Stored(fixture.repository().refs().get(REF));
                fixture.repository().updateRef(
                        RefUpdate.fromWire("refs/heads/new", "0".repeat(40), saved.value()));
                testRuntime.awaitEvents();
                assertThat(changes).extracting(VcResourceModified::revision).containsExactly(saved);
                assertThat(changes.getFirst().oldRevision()).isEqualTo(new VcRevision.Absent());
            } finally {
                subscription.close();
            }
        }
    }

    @Test
    void storesOpaqueXmlWithCallerCommitMetadata() throws Exception {
        Fixture fixture = fixture(Map.of("orion.xml", bytes("<orion/>")));
        VcChangeDescription metadata = new VcChangeDescription(
                new VcChangeAuthor("Configuration editor", "editor@example.test"), "Update configuration");
        try (NativeGitRepositoryProvider provider = fixture.provider();
             GitBlobStorage storage = new GitBlobStorage(
                     new GitFileEvents(new GitFile(provider, REPOSITORY, REF, "orion.xml")))) {
            BlobStorageOperations initial = open(storage);
            VcRevision.Stored saved = save(storage, initial.revision(), bytes("<orion />"), metadata);
            assertThat(storage.readBytes(saved)).isEqualTo(bytes("<orion />"));
            assertThat(initial.readContent()).isEqualTo(bytes("<orion/>"));
            byte[] commit = fixture.repository().readObject(
                    new ObjectId(saved.value())).orElseThrow().data();
            assertThat(new String(commit, StandardCharsets.UTF_8))
                    .contains("author Configuration editor <editor@example.test>")
                    .endsWith("Update configuration\n");
        }
    }

    @Test
    void activatesAnIssuedCertificateWhenConfigurationAndMaterialShareTheGitBranch() throws Exception {
        KeyMaterialId account = new KeyMaterialId("account", 1);
        KeyMaterialId identity = new KeyMaterialId("identity", 1);
        OrionAcmeConfiguration acme = new OrionAcmeConfiguration(true,
                URI.create("acme://letsencrypt.org/staging"),
                "admin@example.test", List.of("example.test"), "ORION", Optional.of(account),
                30, 40, true, false, Optional.empty(), Optional.empty());
        OrionHttpsConfiguration https = new OrionHttpsConfiguration(false, "localhost", 8443, null,
                Optional.of(identity), Optional.empty(),
                        OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                List.of(), Optional.of(acme));
        OrionDocument document = new OrionDocument(new OrionDocument.SystemConfiguration(new AccessControl(),
                Optional.of(https), List.of(), List.of(), List.of(), List.of(), List.of()), List.of());
        ByteArrayOutputStream xml = new ByteArrayOutputStream();
        OrionDocumentCodec.write(document, xml);
        Fixture fixture = fixture(Map.of("orion.xml", xml.toByteArray()));
        try (NativeGitRepositoryProvider provider = fixture.provider();
             KeyMaterialOptions options = KeyMaterialOptions.pkcs12("test-password".toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(fixture.store(),
                     new KeyMaterialCodec(options), testRuntime.events()));
             BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(new GitBlobStorage(new GitFileEvents(
                     new GitFile(provider, REPOSITORY, REF, "orion.xml"))), testRuntime.unstartedEvents())) {
            try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                modification.generateKey("account", Set.of(KeyMaterialPurpose.ACME_ACCOUNT), KeyMaterialAlgorithm.RSA, 2048);
                modification.generateKey("identity", Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA, 2048);
                modification.commit(VcChangeDescription.EMPTY);
            }
            OrionConfigurationEditor editor = new OrionConfigurationEditor(storage, material,
                    testRuntime.events());
            editor.onStart();
            try {
                AcmeCertificateIssuer issuer = new AcmeCertificateIssuer(new AcmeHttpChallengeService()) {
                    @Override
                    public IssuedAcmeCertificate issue(AcmeCertificateIssueRequest request) {
                        try {
                            X500Principal subject =
                                    new X500Principal("CN=example.test");
                            Instant now = Instant.now();
                            X509v3CertificateBuilder builder =
                                    new JcaX509v3CertificateBuilder(subject,
                                            BigInteger.ONE, Date.from(now.minusSeconds(60)),
                                            Date.from(now.plusSeconds(3600)), subject,
                                            request.domainKeyPair().getPublic());
                            X509Certificate certificate =
                                    new JcaX509CertificateConverter().getCertificate(
                                            builder.build(new JcaContentSignerBuilder(
                                                    "SHA256withRSA").build(request.domainKeyPair().getPrivate())));
                            return new IssuedAcmeCertificate(request.domains(), List.of(certificate));
                        } catch (Exception failure) {
                            throw new AssertionError(failure);
                        }
                    }
                };
                AcmeCertificateService service = new AcmeCertificateService(editor, material, issuer,
                        null, testRuntime.executor());
                IssuedAcmeCertificate issued = service.issue(AcmeCertificateService.IssueRequest.EMPTY);
                testRuntime.awaitEvents();
                KeyMaterialId active = editor.current().result().valueOrFailure("configuration")
                        .system().https().orElseThrow().identity().orElseThrow();
                assertThat(active).isEqualTo(new KeyMaterialId("identity", 2));
                assertThat(material.read(active).certificateChain())
                        .containsExactlyElementsOf(issued.certificateChain());
                assertThat(storage.load().result().valueOrFailure("stored configuration").system().https()
                        .orElseThrow().identity()).contains(active);
            } finally {
                editor.onStop();
            }
        }
    }

    @Test
    void allowsReadingMaterialWhileARefChangeIsBeingPublished() throws Exception {
        java.util.concurrent.atomic.AtomicReference<GitBlobStorage> activeStore =
                new java.util.concurrent.atomic.AtomicReference<>();
        try (java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            pro.deta.orion.event.OrionEventManager events = new pro.deta.orion.event.OrionEventManager() {
                @Override
                public void publish(Object key, pro.deta.orion.event.type.OrionEvent event) {
                    if (event instanceof pro.deta.orion.git.nativestorage.RepositoryRefChanged change
                            && activeStore.get() != null) {
                        try {
                            VcRevision observed = executor.submit(() -> {
                                try (BlobStorageOperations operation = activeStore.get().open(new VcRevision.Latest())) {
                                    return operation.revision();
                                }
                            }).get(2, java.util.concurrent.TimeUnit.SECONDS);
                            assertThat(observed)
                                    .isEqualTo(new VcRevision.Stored(change.commit().toHex()));
                        } catch (Exception failure) {
                            throw new AssertionError("Store read is blocked by ref event publication", failure);
                        }
                    }
                    super.publish(key, event);
                }
            };
            events.onStart();
            try (NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(events)) {
                seedEmptyCommit(provider.create(REPOSITORY).valueOrFailure("create repository"));
                try (GitBlobStorage store =
                        new GitBlobStorage(new GitFileEvents(
                                new GitFile(
                                    provider,
                                    REPOSITORY,
                                    REF,
                                    MATERIAL_PATH)))) {
                    activeStore.set(store);
                    VcRevision.Stored saved = save(store, open(store).revision(), bytes("material"));
                    assertThat(open(store).revision()).isEqualTo(saved);
                }
            } finally {
                events.onStop();
            }
        }
    }

    @Test
    void createsMaterialFromItsAppliedRevisionAcrossUnrelatedBranchChanges() throws Exception {
        Fixture fixture = fixture(Map.of("orion.xml", bytes("configuration")));
        GitBlobStorage source = fixture.store();
        VcRevision.Stored base = new VcRevision.Stored(fixture.repository().refs().get(REF));
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("test-password".toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     source, new KeyMaterialCodec(options), testRuntime.events()))) {
            assertThat(material.revision()).isEqualTo(base.value());
            assertThat(material.hasDurableSnapshot()).isFalse();
            NativeGitRepository repository = fixture.repository();
            GitRef branch = repository.ref(REF);
            try (GitFileAccess files = branch.open()) {
                files.entry("orion.xml").write(bytes("updated configuration"));
                VcRevision.Stored commit = files.commit(VcChangeDescription.EMPTY);
                branch.update(files.baseRevision(), commit);
            }
            testRuntime.awaitEvents();
            VcRevision current = source.read(new VcRevision.Latest(), operation -> operation.revision());
            assertThat(current).isNotEqualTo(base);
            assertThat(material.revision()).isEqualTo(base.value());
            KeyMaterialId signing = new KeyMaterialId("signing", 1);
            pro.deta.orion.keymaterial.KeyMaterialOperation modification =
                    material.open(new VcRevision.Latest());
            assertThat(modification.revision()).isEqualTo(base);
            modification.generateKey("signing", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
            modification.commit(VcChangeDescription.EMPTY);
            assertThat(open(source).revision()).isEqualTo(new VcRevision.Stored(material.revision())).isNotEqualTo(base);
            assertThat(material.hasDurableSnapshot()).isTrue();
            assertThat(material.contains(signing)).isTrue();
            assertThat(readGit(fixture.repository(), "orion.xml"))
                    .isEqualTo(bytes("updated configuration"));
        }
    }

    @Test
    void createsMissingMaterialOnExistingBranchWithoutReplacingConfiguration() throws Exception {
        Fixture fixture = fixture(Map.of("orion.xml", bytes("configuration")));
        GitBlobStorage store = fixture.store();

        VcRevision.Stored base = new VcRevision.Stored(fixture.repository().refs().get(REF));
        BlobStorageOperations initial = open(store);
        assertThat(initial.revision()).isEqualTo(base);
        assertThatThrownBy(initial::readContent).isInstanceOf(java.io.UncheckedIOException.class)
                .hasCauseInstanceOf(java.io.FileNotFoundException.class);
        assertThatThrownBy(() -> store.readBytes(base)).isInstanceOf(java.io.UncheckedIOException.class)
                .hasCauseInstanceOf(java.io.FileNotFoundException.class);
        VcRevision.Stored version = save(store, base, bytes("encrypted-material"));

        assertThat(open(store).revision()).isEqualTo(version);
        assertThat(readGit(fixture.repository(), "orion.xml")).isEqualTo(bytes("configuration"));
        assertThat(readGit(fixture.repository(), MATERIAL_PATH))
                .isEqualTo(bytes("encrypted-material"));
        assertThatThrownBy(() -> save(store, base, bytes("unexpected replacement")))
                .isInstanceOf(VcModificationException.class);
    }

    @Test
    void preservesUnrelatedConfigurationChangesWithoutReloadingMaterial() throws Exception {
        Fixture fixture = fixture(Map.of(MATERIAL_PATH, bytes("initial"),
                "orion.xml", bytes("initial config")));
        GitBlobStorage store = fixture.store();
        BlobStorageOperations initial = open(store);
        VcRevision version = initial.revision();
        {
            NativeGitRepository targetRepository = fixture.repository();
            GitRef branch = targetRepository.ref(REF);
            try (GitFileAccess fileAccess = branch.open()) {
                fileAccess.entry("orion.xml").write(bytes("new config"));
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(
                                VcChangeAuthor.EMPTY, "configuration update"));
                branch.update(fileAccess.baseRevision(), commit);
            }
        }

        assertThat(initial.readContent()).isEqualTo(bytes("initial"));
        assertThat(open(store).revision()).isNotEqualTo(version);
        VcRevision.Stored saved = save(store, version, bytes("updated material"));

        assertThat(open(store).revision()).isEqualTo(saved);
        assertThat(readGit(fixture.repository(), "orion.xml")).isEqualTo(bytes("new config"));
        assertThat(readGit(fixture.repository(), MATERIAL_PATH))
                .isEqualTo(bytes("updated material"));
    }

    @Test
    void rejectsAStaleFileRevisionAtPublication() throws Exception {
        Fixture fixture = fixture(Map.of(MATERIAL_PATH, bytes("initial")));
        GitBlobStorage first = fixture.store();
        GitBlobStorage second = fixture.store();
        VcRevision firstRevision = open(first).revision();

        VcRevision secondRevision = open(second).revision();

        save(first, firstRevision, bytes("first"));

        assertThatThrownBy(() -> save(second, secondRevision, bytes("second")))
                .isInstanceOf(VcModificationException.class);
        assertThat(open(first).readContent()).isEqualTo(bytes("first"));
    }

    @Test
    void rejectsAnUpdateCommittedBetweenPreparationAndPublication() throws Exception {
        NativeGitRepositoryProvider backend = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        NativeGitRepository repository = backend.create(REPOSITORY).valueOrFailure("create repository");
        {
            NativeGitRepository targetRepository = repository;
            seedEmptyCommit(targetRepository);
            GitRef branch = targetRepository.ref(REF);
            try (GitFileAccess fileAccess = branch.open()) {
                fileAccess.entry(MATERIAL_PATH).write(bytes("initial"));
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "seed repository"));
                branch.update(fileAccess.baseRevision(), commit);
            }
        }
        InterleavingProvider provider =
                new InterleavingProvider(
                        backend,
                        () -> {
                            try {
                                NativeGitRepository targetRepository =
                                        backend.openForWrite(REPOSITORY)
                                                .valueOrFailure("repository");
                                GitRef branch = targetRepository.ref(REF);
                                try (GitFileAccess fileAccess =
                                        branch.open()) {
                                    fileAccess.entry("orion.xml").write(bytes("concurrent configuration"));
                                    fileAccess.entry(MATERIAL_PATH).write(bytes("concurrent material"));
                                    VcRevision.Stored commit = fileAccess.commit(
                                            new VcChangeDescription(
                                                    VcChangeAuthor.EMPTY,
                                                    "concurrent update"));
                                    branch.update(fileAccess.baseRevision(), commit);
                                }
                            } catch (Exception failure) {
                                throw new IllegalStateException(failure);
                            }
                        });
        GitBlobStorage store = new GitBlobStorage(new GitFileEvents(
                new GitFile(
                    provider,
                    REPOSITORY,
                    REF,
                    MATERIAL_PATH)));
        VcRevision observedVersion = open(store).revision();

        assertThatThrownBy(() -> save(store, observedVersion,
                bytes("stale material")))
                .isInstanceOf(VcModificationException.class);

        assertThat(readGit(repository, MATERIAL_PATH)).isEqualTo(bytes("concurrent material"));
        assertThat(readGit(repository, "orion.xml")).isEqualTo(bytes("concurrent configuration"));
    }

    @Test
    void publishesMissingMaterialThroughRemoteProviderAndPreservesConfiguration() throws Exception {
        Path worktree = tempDir.resolve("worktree");
        Path bare = tempDir.resolve("upstream.git");
        Git git = Git.init().setDirectory(worktree.toFile()).setInitialBranch("main").call();
        Files.write(worktree.resolve("orion.xml"), bytes("configuration"));
        git.add().addFilepattern("orion.xml").call();
        git.commit().setMessage("configuration").setAuthor("Test", "test@example.invalid").call();
        try (Git ignored = Git.cloneRepository()
                .setURI(worktree.toUri().toString())
                .setDirectory(bare.toFile())
                .setBare(true)
                .call()) {
            // Bare fixture is ready.
        }

        NativeGitRepositoryFactory factory = new NativeGitRepositoryFactory(
                pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.inMemory(testRuntime.events()));
        BootstrapSourceConfig source = new BootstrapSourceConfig();
        source.setLocation("git+" + bare.toUri());
        source.setRef(REF);
        source.setPath(MATERIAL_PATH);
        String repositoryName = factory.resolveProvisional("material", source, true).orElseThrow();
        GitBlobStorage store = new GitBlobStorage(new GitFileEvents(
                new GitFile(
                    factory.provider(),
                    repositoryName,
                    NativeGitRepositoryFactory.sourceRefName(source),
                    NativeGitRepositoryFactory.repositoryPath(source.getPath()))));

        VcRevision base = open(store).revision();
        assertThatThrownBy(() -> store.readBytes(new VcRevision.Latest()))
                .isInstanceOf(java.io.UncheckedIOException.class)
                .hasCauseInstanceOf(java.io.FileNotFoundException.class);
        testRuntime.awaitEvents();
        List<VcRevision> revisions = new CopyOnWriteArrayList<>();
        try (Subscription ignored = testRuntime.events().subscribe(VcResourceModified.class, event -> {
            if (store.id().equals(event.resourceId())) revisions.add(event.revision());
        })) {
            VcRevision.Stored saved = save(store, base, bytes("encrypted-material"));
            testRuntime.awaitEvents();
            assertThat(revisions).containsExactly(saved);
        }

        Path checkout = tempDir.resolve("checkout");
        try (Git ignored = Git.cloneRepository()
                .setURI(bare.toUri().toString())
                .setDirectory(checkout.toFile())
                .call()) {
            assertThat(Files.readAllBytes(checkout.resolve("orion.xml"))).isEqualTo(bytes("configuration"));
            assertThat(Files.readAllBytes(checkout.resolve(MATERIAL_PATH)))
                    .isEqualTo(bytes("encrypted-material"));
        } finally {
            git.close();
        }
    }

    @Test
    void reportsOnlyFileChangesAndReadsTheirExactCommits() throws Exception {
        Fixture fixture = fixture(Map.of(MATERIAL_PATH, bytes("initial")));
        try (GitBlobStorage store = fixture.store()) {
            testRuntime.awaitEvents();
            List<VcRevision.Stored> revisions = new CopyOnWriteArrayList<>();
            GitFile file = new GitFile(fixture.provider(), REPOSITORY, REF, MATERIAL_PATH);
            GitFileEvents source = new GitFileEvents(file);
            testRuntime.own(source);
            testRuntime.own(source.events().subscribe(GitFileChanged.class, event -> {
                if (source.matches(event)) revisions.add(new VcRevision.Stored(event.revision().toHex()));
            }));
            {
                NativeGitRepository targetRepository = fixture.repository();
                GitRef branch = targetRepository.ref(REF);
                try (GitFileAccess access = branch.open()) {
                    access.entry("orion.xml").write(bytes("updated configuration"));
                    VcRevision.Stored commit = access.commit(
                            new VcChangeDescription(
                                    VcChangeAuthor.EMPTY, "unrelated file"));
                    branch.update(access.baseRevision(), commit);
                }
            }
            {
                NativeGitRepository targetRepository = fixture.repository();
                targetRepository.updateRef(RefUpdate.fromWire(
                        "refs/heads/other", "0".repeat(40), targetRepository.refs().get(REF)));
                GitRef branch = targetRepository.ref("refs/heads/other");
                try (GitFileAccess access = branch.open()) {
                    access.entry(MATERIAL_PATH).write(bytes("other branch"));
                    VcRevision.Stored commit = access.commit(
                            new VcChangeDescription(VcChangeAuthor.EMPTY, "other branch"));
                    branch.update(access.baseRevision(), commit);
                }
            }
            testRuntime.awaitEvents();
            assertThat(revisions).isEmpty();
            VcRevision.Stored first = save(store, open(store).revision(), bytes("first"));
            VcRevision.Stored second = save(store, first, bytes("second"));
            testRuntime.awaitEvents();
            assertThat(revisions).containsExactly(first, second);
            assertThat(store.readBytes(first)).isEqualTo(bytes("first"));
            assertThat(store.readBytes(second)).isEqualTo(bytes("second"));
        }
    }

    @Test
    void retainsRunningMaterialWhenAnExternalUpdateReplacesItsHistory() throws Exception {
        char[] password = "test-password".toCharArray();
        InMemoryBlobStorage external = emptyMaterialStore();
        KeyMaterialId original = new KeyMaterialId("original", 1);
        KeyMaterialId local = new KeyMaterialId("local", 1);
        KeyMaterialId added = new KeyMaterialId("added", 1);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(password);
             OrionKeyMaterial writer = OrionKeyMaterial.open(new KeyMaterialRepository(
                     external,
                     new KeyMaterialCodec(options),
                     testRuntime.unstartedEvents()))) {
            try (KeyMaterialOperation modification = writer.open(new VcRevision.Stored(writer.revision()))) {
                modification.generateKey("original", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                modification.commit(VcChangeDescription.EMPTY);
            }
            Fixture fixture = fixture(Map.of(MATERIAL_PATH, open(external).readContent()));
            try (OrionKeyMaterial running = OrionKeyMaterial.open(new KeyMaterialRepository(
                    fixture.store(),
                    new KeyMaterialCodec(options),
                    testRuntime.events()))) {
                try (KeyMaterialOperation modification = running.open(new VcRevision.Stored(running.revision()))) {
                    modification.generateKey("local", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
                testRuntime.awaitEvents();
                String localRevision = running.revision();
                try (KeyMaterialOperation modification = writer.open(new VcRevision.Stored(writer.revision()))) {
                    modification.generateKey("added", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
                {
                    NativeGitRepository targetRepository = fixture.repository();
                    GitRef branch = targetRepository.ref(REF);
                    try (GitFileAccess access = branch.open()) {
                        access.entry(MATERIAL_PATH).write(open(external).readContent());
                        VcRevision.Stored commit = access.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY, "external KMS update"));
                        branch.update(access.baseRevision(), commit);
                    }
                }
                testRuntime.awaitEvents();
                assertThat(running.contains(original)).isTrue();
                assertThat(running.contains(added)).isFalse();
                assertThat(running.contains(local)).isTrue();
                assertThat(running.revision()).isEqualTo(localRevision);
                try (OrionKeyMaterial reopened = OrionKeyMaterial.open(new KeyMaterialRepository(
                        fixture.store(),
                        new KeyMaterialCodec(options),
                        testRuntime.unstartedEvents()))) {
                    assertThat(reopened.contains(original)).isTrue();
                    assertThat(reopened.contains(added)).isTrue();
                    assertThat(reopened.contains(local)).isFalse();
                    assertThat(open(fixture.store()).revision()).isEqualTo(new VcRevision.Stored(reopened.revision()));
                }
            }
        }
    }

    @Test
    void reloadsCommittedMaterialAndRetainsItWhenTheNextUpdateIsCorrupt() throws Exception {
        KeyMaterialId original = new KeyMaterialId("original", 1);
        KeyMaterialId added = new KeyMaterialId("added", 1);
        InMemoryBlobStorage external = emptyMaterialStore();
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12("test-password".toCharArray());
             OrionKeyMaterial writer = OrionKeyMaterial.open(new KeyMaterialRepository(
                     external, new KeyMaterialCodec(options), testRuntime.unstartedEvents()))) {
            try (KeyMaterialOperation modification = writer.open(new VcRevision.Stored(writer.revision()))) {
                modification.generateKey("original", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                modification.commit(VcChangeDescription.EMPTY);
            }
            Fixture fixture = fixture(Map.of(MATERIAL_PATH, open(external).readContent()));
            try (OrionKeyMaterial running = OrionKeyMaterial.open(new KeyMaterialRepository(
                    fixture.store(), new KeyMaterialCodec(options), testRuntime.events()))) {
                pro.deta.orion.keymaterial.KeyMaterialOperation stale = running.open(new VcRevision.Stored(running.revision()));
                try (KeyMaterialOperation modification = writer.open(new VcRevision.Stored(writer.revision()))) {
                    modification.generateKey("added", Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
                {
                    NativeGitRepository targetRepository = fixture.repository();
                    GitRef branch = targetRepository.ref(REF);
                    try (GitFileAccess access = branch.open()) {
                        access.entry(MATERIAL_PATH).write(open(external).readContent());
                        VcRevision.Stored commit = access.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY, "append material"));
                        branch.update(access.baseRevision(), commit);
                    }
                }
                testRuntime.awaitEvents();
                assertThat(running.contains(added)).isTrue();
                String saved = fixture.repository().refs().get(REF);
                assertThat(running.revision()).isEqualTo(saved);
                assertThatThrownBy(() -> stale.commit(VcChangeDescription.EMPTY))
                        .isInstanceOf(BlobStorageConflictException.class);

                {
                    NativeGitRepository targetRepository = fixture.repository();
                    GitRef branch = targetRepository.ref(REF);
                    try (GitFileAccess access = branch.open()) {
                        access.entry(MATERIAL_PATH).write(new byte[] {1, 2, 3});
                        VcRevision.Stored commit = access.commit(
                                new VcChangeDescription(
                                        VcChangeAuthor.EMPTY, "corrupt material"));
                        branch.update(access.baseRevision(), commit);
                    }
                }
                testRuntime.awaitEvents();
                assertThat(running.contains(original)).isTrue();
                assertThat(running.contains(added)).isTrue();
                assertThat(running.revision()).isEqualTo(saved);
                assertThat(running.sign(original, new byte[]{1})).isNotEmpty();
            }
        }
    }


    @Test
    void writesWithoutReadingTheOriginalBlob() throws Exception {
        CountingFixture fixture = countingFixture(Map.of(MATERIAL_PATH, bytes("original")));
        GitBlobStorage store = fixture.store();
        VcRevision.Stored base = new VcRevision.Stored(fixture.repository().refs().get(REF));

        try (BlobStorageOperations operation = store.open(base)) {
            operation.write(bytes("replacement"));
            assertThat(operation.readContent()).isEqualTo(bytes("replacement"));
            assertThat(fixture.provider().opens).hasValue(0);
            operation.commit(VcChangeDescription.EMPTY);
        }

        assertThat(readGit(fixture.repository(), MATERIAL_PATH)).isEqualTo(bytes("replacement"));
    }

    @Test
    void readsTheOriginalBlobOncePerOperation() throws Exception {
        CountingFixture fixture = countingFixture(Map.of(MATERIAL_PATH, bytes("original")));
        GitBlobStorage store = fixture.store();
        VcRevision.Stored base = new VcRevision.Stored(fixture.repository().refs().get(REF));

        try (BlobStorageOperations operation = store.open(base)) {
            assertThat(fixture.provider().opens).hasValue(0);
            assertThat(operation.readContent()).isEqualTo(bytes("original"));
            assertThat(operation.readContent()).isEqualTo(bytes("original"));
        }

        assertThat(fixture.provider().opens).hasValue(1);
    }

    @Test
    void readsThePinnedRevisionAndRejectsAStaleWriteAfterAnExternalChange() throws Exception {
        Fixture fixture = fixture(Map.of(MATERIAL_PATH, bytes("original")));
        GitBlobStorage store = fixture.store();
        BlobStorageOperations operation = open(store);

        writeGit(fixture.repository(), MATERIAL_PATH, bytes("external"));
        assertThat(operation.readContent()).isEqualTo(bytes("original"));
        operation.write(bytes("stale"));

        assertThatThrownBy(() -> operation.commit(VcChangeDescription.EMPTY))
                .isInstanceOf(VcModificationException.class);
        assertThat(readGit(fixture.repository(), MATERIAL_PATH)).isEqualTo(bytes("external"));
    }

    @Test
    void confirmsTheOpenedRevisionWithoutPublishingWhenNothingWasWritten() throws Exception {
        Fixture fixture = fixture(Map.of(MATERIAL_PATH, bytes("original"), "orion.xml", bytes("configuration")));
        GitBlobStorage store = fixture.store();
        BlobStorageOperations operation = open(store);
        VcRevision base = operation.revision();

        VcRevision.Stored external = writeGit(fixture.repository(), "orion.xml", bytes("other configuration"));
        assertThat(operation.readContent()).isEqualTo(bytes("original"));

        assertThat(operation.commit(VcChangeDescription.EMPTY)).isEqualTo(base);
        assertThat(fixture.repository().refs().get(REF)).isEqualTo(external.value());
    }

    @Test
    void rejectsACommitOfAnUnknownStoredRevision() throws Exception {
        Fixture fixture = fixture(Map.of(MATERIAL_PATH, bytes("original")));
        GitBlobStorage store = fixture.store();
        VcRevision.Stored unknown = new VcRevision.Stored("0123456789abcdef0123456789abcdef01234567");

        try (BlobStorageOperations operation = store.open(unknown)) {
            assertThatThrownBy(() -> operation.commit(VcChangeDescription.EMPTY))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void rejectsAccessAfterClose() throws Exception {
        CountingFixture fixture = countingFixture(Map.of(MATERIAL_PATH, bytes("original")));
        GitBlobStorage store = fixture.store();
        BlobStorageOperations operation = store.open(new VcRevision.Stored(fixture.repository().refs().get(REF)));

        operation.close();

        assertThatThrownBy(operation::readContent).isInstanceOf(IllegalStateException.class)
                .hasMessage("Blob operation is closed");
        assertThatThrownBy(() -> operation.write(bytes("late"))).isInstanceOf(IllegalStateException.class)
                .hasMessage("Blob operation is closed");
        assertThatThrownBy(() -> operation.commit(VcChangeDescription.EMPTY)).isInstanceOf(IllegalStateException.class)
                .hasMessage("Blob operation is closed");
        assertThat(fixture.provider().opens).hasValue(0);
    }

    private Fixture fixture(Map<String, byte[]> initialFiles) throws Exception {
        NativeGitRepositoryFactory factory = new NativeGitRepositoryFactory(
                pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.inMemory(testRuntime.events()));
        NativeGitRepository repository = factory.provider().create(REPOSITORY).valueOrFailure("create repository");
        {
            NativeGitRepository targetRepository = repository;
            seedEmptyCommit(targetRepository);
            GitRef branch = targetRepository.ref(REF);
            try (GitFileAccess fileAccess = branch.open()) {
                for (Map.Entry<String, byte[]> fileEntry : initialFiles.entrySet()) {
                    fileAccess.entry(fileEntry.getKey()).write(fileEntry.getValue());
                }
                VcRevision.Stored commit = fileAccess.commit(
                        new VcChangeDescription(VcChangeAuthor.EMPTY, "seed repository"));
                branch.update(fileAccess.baseRevision(), commit);
            }
        }
        testRuntime.own(factory.provider());
        testRuntime.awaitEvents();
        return new Fixture(repository, factory.provider());
    }

    private BlobStorageOperations open(BlobStorage store) {
        BlobStorageOperations operation = store.open(new VcRevision.Latest());
        testRuntime.own(operation);
        return operation;
    }

    private static VcRevision.Stored save(BlobStorage store, VcRevision revision, byte[] content)
            throws IOException {
        return save(store, revision, content, VcChangeDescription.EMPTY);
    }

    private static VcRevision.Stored save(BlobStorage store, VcRevision revision, byte[] content,
                                         VcChangeDescription description) throws IOException {
        VcRevision.ReadTarget target = switch (revision) {
            case VcRevision.Stored stored -> stored;
            case VcRevision.Absent absent -> absent;
        };
        try (BlobStorageOperations operation = store.open(target)) {
            operation.write(content);
            return operation.commit(description);
        }
    }

    private static byte[] readGit(NativeGitRepository repository, String path) throws Exception {
        try (GitFileAccess access = repository.ref(REF).open()) {
            return access.entry(path).readBytes();
        }
    }

    private static void seedEmptyCommit(NativeGitRepository repository) throws Exception {
        ObjectId tree = repository.writeObject(GitObjectType.TREE, new byte[0]);
        String text = "tree " + tree.toHex() + "\n"
                + "author Test <test@example.invalid> 1 +0000\n"
                + "committer Test <test@example.invalid> 1 +0000\n\nseed\n";
        ObjectId commit = repository.writeObject(GitObjectType.COMMIT, bytes(text));
        pro.deta.orion.git.nativestorage.GitOperationException.requireSuccess(
                List.of(repository.updateRef(RefUpdate.fromWire(REF, "0".repeat(40), commit.toHex()))));
    }

    private InMemoryBlobStorage emptyMaterialStore() {
        return testRuntime.pkcs12Store("test-password".toCharArray());
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private record Fixture(
            NativeGitRepository repository,
            NativeGitRepositoryProvider provider) {
        private GitBlobStorage store() {
            return new GitBlobStorage(new GitFileEvents(
                    new GitFile(provider, REPOSITORY, REF, MATERIAL_PATH)));
        }
    }

    private CountingFixture countingFixture(Map<String, byte[]> initialFiles) throws Exception {
        CountingProvider provider = new CountingProvider();
        testRuntime.own(provider);
        NativeGitRepository repository = provider.create(REPOSITORY).valueOrFailure("create repository");
        seedEmptyCommit(repository);
        try (GitFileAccess fileAccess = repository.ref(REF).open()) {
            for (Map.Entry<String, byte[]> fileEntry : initialFiles.entrySet()) {
                fileAccess.entry(fileEntry.getKey()).write(fileEntry.getValue());
            }
            VcRevision.Stored commit = fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "seed repository"));
            repository.ref(REF).update(fileAccess.baseRevision(), commit);
        }
        testRuntime.awaitEvents();
        return new CountingFixture(repository, provider);
    }

    private static VcRevision.Stored writeGit(NativeGitRepository repository, String path, byte[] content)
            throws Exception {
        GitRef branch = repository.ref(REF);
        try (GitFileAccess access = branch.open()) {
            access.entry(path).write(content);
            VcRevision.Stored commit = access.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "external update"));
            branch.update(access.baseRevision(), commit);
            return commit;
        }
    }

    private record CountingFixture(NativeGitRepository repository, CountingProvider provider) {
        private GitBlobStorage store() {
            return new GitBlobStorage(new GitFileEvents(
                    new GitFile(provider, REPOSITORY, REF, MATERIAL_PATH)));
        }
    }

    /** Counts {@code openFiles} calls on the retained repository, which pinned reads use. */
    private final class CountingProvider extends NativeGitRepositoryProvider {
        private final AtomicInteger opens = new AtomicInteger();
        private NativeGitRepository view;

        private CountingProvider() {
            super(pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.inMemory(testRuntime.events()));
        }

        @Override
        public synchronized NativeGitRepository retained(String repositoryName) {
            if (view == null) {
                NativeGitRepository source = super.retained(repositoryName);
                view = new NativeGitRepository(repositoryName, source.storage(), source.index(), source.events()) {
                    @Override
                    public GitFileAccess openFiles(VcRevision.ReadTarget target) {
                        opens.incrementAndGet();
                        return super.openFiles(target);
                    }
                };
            }
            return view;
        }
    }

    private final class InterleavingProvider extends NativeGitRepositoryProvider {
        @Override
        public void close() {
            delegate.close();
        }

        private final NativeGitRepositoryProvider delegate;
        private final Runnable beforePublish;
        private boolean interleaved;

        private InterleavingProvider(NativeGitRepositoryProvider delegate, Runnable beforePublish) {
            super(pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.inMemory(testRuntime.events()));
            this.delegate = delegate;
            this.beforePublish = beforePublish;
        }

        @Override
        public NativeGitRepository retained(String repositoryName) {
            return delegate.retained(repositoryName);
        }

        @Override
        public boolean exists(String repositoryName) {
            return delegate.exists(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> find(String repositoryName) {
            return delegate.find(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> create(String repositoryName) {
            return delegate.create(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> openForWrite(String repositoryName) {
            if (!interleaved) {
                interleaved = true;
                beforePublish.run();
            }
            return delegate.openForWrite(repositoryName);
        }
    }
}
