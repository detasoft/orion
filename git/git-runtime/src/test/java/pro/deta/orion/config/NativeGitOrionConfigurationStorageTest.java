package pro.deta.orion.config;

import pro.deta.orion.util.Subscription;
import pro.deta.orion.test.integration.git.FileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.git.fileapi.GitBlobStorage;

import pro.deta.orion.git.fileapi.GitFile;

import pro.deta.orion.git.fileapi.GitFileEvents;

import pro.deta.orion.util.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.proxy.NativeGitRepositoryFactory;
import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.bootstrap.config.BootstrapConfigurationSourceConfig;

import pro.deta.orion.internal.ChangeMetadata;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.OrionDocument;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import pro.deta.orion.git.nativestorage.RepositoryRefChanged;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NativeGitOrionConfigurationStorageTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final String ACL_PATH = "config/orion.xml";

    @Test
    void requiresConfigurationRepositoryBootstrap() {
        NativeGitRepositoryFactory factory = new NativeGitRepositoryFactory(
                pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.inMemory(testRuntime.events()));
        assertThatThrownBy(() -> factory.fileEvents(
                NativeGitRepositoryFactory.CONFIGURATION_SOURCE, new BootstrapConfigurationSourceConfig()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("resolved repository").hasMessageContaining("configuration");
    }

    @Test
    void resolverUsesRepositoryBackedSourceAlias() throws Exception {
        String secondaryPath = "config/roles.xml";
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        NativeGitRepository repository = provider.create("bootstrap/proxy-alias")
                .valueOrFailure("create proxy alias");
        FileTestSupport.initialize(repository, "refs/heads/main");
        try (GitFileAccess fileAccess =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/main")))) {
            fileAccess.write(ACL_PATH, bytes("resolved acl"));
            fileAccess.write(secondaryPath, bytes("resolved roles"));
            repository.refUpdate(
                    repository.ref("refs/heads/main"),
                    fileAccess.revision(),
                    fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "seed")));
        }

        OrionVersionedConfigurationStorage storage = new BlobOrionConfigurationStorage(new GitBlobStorage(
                new GitFileEvents(
                new GitFile(
                    provider,
                    "bootstrap/proxy-alias",
                    "refs/heads/main",
                    ACL_PATH))), testRuntime.unstartedEvents());

        assertThat(storage.load().result().valueOrFailure("Cannot read configuration document"))
                .isEqualTo(document("resolved acl"));
        storage.save(
                repository.index().resolve(new VcRevision.Ref("refs/heads/main")),
                document("updated ACL"),
                new ChangeMetadata(UserEmail.EMPTY, "update"));
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/main")),
                                        file -> file.readBytes(secondaryPath)))
                .isEqualTo(bytes("resolved roles"));
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository
                                                .index()
                                                .resolve(repository.ref("refs/heads/main")),
                                        file -> file.readBytes(ACL_PATH)))
                .isEqualTo(bytes("updated ACL"));
    }

    @Test
    void usesOneCanonicalResolvedIdentityForEncodedReadsAndWrites(@TempDir Path root)
            throws Exception {
        NativeGitRepositoryFactory provider = new NativeGitRepositoryFactory(
                pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.file(root, testRuntime.events()));
        NativeGitRepository selected = provider.provider().create("team/repo")
                .valueOrFailure("selected repository");
        String ref = "refs/heads/configuration";
        FileTestSupport.initialize(selected, ref);
        try (GitFileAccess fileAccess = selected.files().open(selected.index().resolve(selected.ref(ref)))) {
            fileAccess.write(ACL_PATH, bytes("selected ACL"));
            selected.refUpdate(
                    selected.ref(ref),
                    fileAccess.revision(),
                    fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "seed")));
        }

        BootstrapConfigurationSourceConfig configuration = config();
        configuration.setLocation("local:team%2Frepo");
        configuration.setRef("configuration");
        configuration.setCreateDefaultIfMissing(false);
        provider.resolveProvisional(NativeGitRepositoryFactory.CONFIGURATION_SOURCE, configuration, false);
        assertThat(provider.bootstrapRepositoryName(NativeGitRepositoryFactory.CONFIGURATION_SOURCE))
                .contains("team/repo");
        OrionVersionedConfigurationStorage storage =
                new BlobOrionConfigurationStorage(new GitBlobStorage(provider.fileEvents(
                NativeGitRepositoryFactory.CONFIGURATION_SOURCE, configuration)), testRuntime.unstartedEvents());

        OrionDocumentRevision loaded = storage.load();
        assertThat(loaded.result()
                .valueOrFailure("Cannot read configuration document")).isEqualTo(document("selected ACL"));
        storage.save(
                loaded.revision(),
                document("versioned update"),
                new ChangeMetadata(UserEmail.EMPTY, "versioned update"));

        assertThat(
                        selected.files()
                                .<byte[], Exception>read(
                                        selected.index().resolve(selected.ref(ref)), file -> file.readBytes(ACL_PATH)))
                .isEqualTo(bytes("versioned update"));
        assertThat(provider.provider().repositoryNames()).containsExactly("team/repo");
    }

    @Test
    void storageDoesNotCreateRepositoryDuringAclStartup() {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());

        assertThatThrownBy(() -> resolvedStorage(provider, ACL_PATH))
                .isInstanceOf(IllegalStateException.class);
        assertThat(provider.repositoryNames()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void createsConfiguredRepositoryAndCommitsInitialAcl(boolean useDefaults, @TempDir Path rootDirectory) {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events());
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);

        assertThat(storage.load().revision()).isInstanceOf(VcRevision.Absent.class);
        assertThat(storage.load().result()).isInstanceOf(Result.Failure.class);
        assertThat(((Result.Failure<?>) storage.load().result()).code())
                .isEqualTo(Result.FailureCode.NOT_FOUND);

        VcRevision.Stored saved = storage.save(
                new VcRevision.Absent(),
                document("initial acl"),
                new ChangeMetadata(useDefaults ? UserEmail.EMPTY : new UserEmail("root", "root@example.test"),
                        useDefaults ? "" : "bootstrap ACL"));

        OrionDocumentRevision snapshot = storage.load();
        assertThat(snapshot.result()
                .valueOrFailure("Cannot read configuration document")).isEqualTo(document("initial acl"));
        assertThat(snapshot.revision()).isEqualTo(saved);
        assertThat(provider.repositoryNames()).containsExactly("internal/configuration");
        NativeGitRepository repository = provider.find("internal/configuration").valueOrFailure("repository");
        byte[] commit =
                repository
                        .readObject(
                                new ObjectId(saved.value()))
                        .orElseThrow()
                        .data();
        String identity = useDefaults ? "orion <orion@localhost>" : "root <root@example.test>";
        assertThat(new String(commit, StandardCharsets.UTF_8))
                .contains("\nauthor " + identity + " ", "\ncommitter " + identity + " ")
                .endsWith("\n\n" + (useDefaults ? "update files" : "bootstrap ACL") + "\n");
    }

    @Test
    void reusesExistingRepositoryAndConfiguredRefAfterRestart(@TempDir Path rootDirectory) {
        try (NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events())) {
            OrionVersionedConfigurationStorage first = preparedStorage(provider);
            first.save(
                    new VcRevision.Absent(),
                    document("persisted acl"),
                    new ChangeMetadata(UserEmail.EMPTY, "bootstrap ACL"));
            testRuntime.awaitEvents();
        }
        try (NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events())) {
            OrionVersionedConfigurationStorage restarted = preparedStorage(provider);
            assertThat(
                            restarted
                                    .load()
                                    .result().valueOrFailure("Cannot read configuration document"))
                    .isEqualTo(document("persisted acl"));
        }
    }

    @Test
    void createsMissingDocumentThroughEditorAtTheExistingStorageRevision(
            @TempDir Path rootDirectory) throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events());
        NativeGitRepository repository = provider.create("internal/configuration")
                .valueOrFailure("repository");
        FileTestSupport.initialize(repository, "refs/heads/configuration");
        try (GitFileAccess fileAccess =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/configuration")))) {
            fileAccess.write("README.md", bytes("not an ACL"));
            repository.refUpdate(
                    repository.ref("refs/heads/configuration"),
                    fileAccess.revision(),
                    fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "add readme")));
        }

        OrionVersionedConfigurationStorage storage = preparedStorage(provider);

        OrionConfigurationEditor editor = editor(storage);
        OrionDocumentRevision read = editor.load();
        Result<OrionDocument> result = read.result();
        assertThat(read.revision())
                .isEqualTo(
                        repository.index().resolve(new VcRevision.Ref("refs/heads/configuration")));

        assertThat(result).isInstanceOf(Result.Failure.class);
        assertThat(((Result.Failure<?>) result).code()).isEqualTo(Result.FailureCode.NOT_FOUND);
        OrionConfigurationModification edit =
                editor.edit(
                        new OrionDocumentRevision(Result.of(document("created ACL")), read.revision()),
                        ChangeMetadata.EMPTY);
        edit.apply();
        assertThat(storage.load().result().valueOrFailure("Cannot read configuration document"))
                .isEqualTo(document("created ACL"));
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/configuration")),
                                        file -> file.readBytes("README.md")))
                .isEqualTo(bytes("not an ACL"));
    }

    @Test
    void rejectsConcurrentCreationAfterEditorReadsAnEmptyVersionedStorage() throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.inMemory(testRuntime.events());
        NativeGitRepository repository =
                provider.create("internal/configuration").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "refs/heads/configuration");
        try (GitFileAccess access =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/configuration")))) {
            access.write("README.md", bytes("existing file"));
            repository.refUpdate(
                    repository.ref("refs/heads/configuration"),
                    access.revision(),
                    access.commit(VcChangeDescription.EMPTY));
        }

        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        OrionConfigurationEditor editor = editor(storage);
        OrionDocumentRevision read = editor.load();
        OrionConfigurationModification edit =
                editor.edit(
                        new OrionDocumentRevision(Result.of(document("losing ACL")), read.revision()),
                        ChangeMetadata.EMPTY);
        editor.edit(
                        new OrionDocumentRevision(Result.of(document("winning ACL")), read.revision()),
                        ChangeMetadata.EMPTY)
                .apply();

        assertThatThrownBy(edit::apply)
                .isInstanceOf(OrionConfigurationConcurrentUpdateException.class);
        assertThat(storage.load().result().valueOrFailure("Cannot read configuration document"))
                .isEqualTo(document("winning ACL"));
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/configuration")),
                                        file -> file.readBytes("README.md")))
                .isEqualTo(bytes("existing file"));
    }

    private OrionConfigurationEditor editor(OrionVersionedConfigurationStorage storage) {
        return new OrionConfigurationEditor(
                storage,
                pro.deta.orion.keymaterial.OrionKeyMaterial.unavailable(),
                testRuntime.events());
    }

    @Test
    void retainsTheStorageRevisionWhenTheDocumentCannotBeDecoded() throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.inMemory(testRuntime.events());
        NativeGitRepository repository =
                provider.create("internal/configuration").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "refs/heads/configuration");
        try (GitFileAccess access =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/configuration")))) {
            access.write(ACL_PATH, "<broken".getBytes(StandardCharsets.UTF_8));
            repository.refUpdate(
                    repository.ref("refs/heads/configuration"),
                    access.revision(),
                    access.commit(VcChangeDescription.EMPTY));
        }

        OrionConfigurationEditor editor = editor(preparedStorage(provider));
        OrionDocumentRevision read = editor.load();

        assertThat(read.result())
                .isInstanceOfSatisfying(
                        Result.Failure.class,
                        failure ->
                                assertThat(failure.code()).isEqualTo(Result.FailureCode.INVALID_CONTENT));
        assertThat(read.revision())
                .isEqualTo(
                        repository.index().resolve(new VcRevision.Ref("refs/heads/configuration")));
        assertThatThrownBy(() -> editor.edit(new VcRevision.Stored("stale"), ChangeMetadata.EMPTY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Cannot load configuration for update");
    }

    @Test
    void loadsOnlyTheConfiguredFile(@TempDir Path rootDirectory) throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events());
        NativeGitRepository repository = provider.create("internal/configuration")
                .valueOrFailure("repository");
        FileTestSupport.initialize(repository, "refs/heads/configuration");
        try (GitFileAccess fileAccess =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/configuration")))) {
            fileAccess.write(ACL_PATH, bytes("primary ACL"));
            repository.refUpdate(
                    repository.ref("refs/heads/configuration"),
                    fileAccess.revision(),
                    fileAccess.commit(
                            new VcChangeDescription(VcChangeAuthor.EMPTY, "add primary ACL")));
        }

        OrionVersionedConfigurationStorage storage = resolvedStorage(provider, ACL_PATH);

        Result<OrionDocument> result = storage.load().result();

        assertThat(result.valueOrFailure("configured ACL")).isEqualTo(document("primary ACL"));
    }

    @Test
    void reportsExactSnapshotsOfAcceptedUpdatesEvenAfterTheBranchMoves(@TempDir Path rootDirectory)
            throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events());
        CountDownLatch processingFirstUpdate = new CountDownLatch(1);
        CountDownLatch resumeProcessing = new CountDownLatch(1);
        AtomicBoolean gateFailed = new AtomicBoolean();
        testRuntime.events().subscribe(RepositoryRefChanged.class, event -> {
            if (!event.ref().value().equals("refs/heads/configuration")) return;
            pauseActivation(processingFirstUpdate, resumeProcessing, gateFailed);
        });
        {
            OrionVersionedConfigurationStorage storage = preparedStorage(provider);
            OrionConfigurationEditor editor = editor(storage);
            testRuntime.own(editor::onStop);
            editor.onStart();
            List<VcRevision> active = recordActivations(storage, editor);
            List<OrionDocumentRevision> changes = new ArrayList<>();
            Subscription subscription = testRuntime.events().subscribe(ConfigurationChanged.class, event -> {
                if (event.storage() == storage) changes.add(event.snapshot());
            });
            try {
                VcRevision.Stored first = storage.save(new VcRevision.Absent(), document("first"),
                        new ChangeMetadata(UserEmail.EMPTY, "first"));
                assertThat(processingFirstUpdate.await(5, TimeUnit.SECONDS)).isTrue();
                {
                    NativeGitRepository modifiedRepository = provider.find("internal/configuration").valueOrFailure("repository");
                    FileTestSupport.initialize(modifiedRepository, "refs/heads/other");
                    try (GitFileAccess access =
                            modifiedRepository
                                    .files()
                                    .open(modifiedRepository.index().resolve(modifiedRepository.ref("refs/heads/other")))) {
                        access.write(ACL_PATH, bytes("other"));
                        modifiedRepository.refUpdate(
                                modifiedRepository.ref("refs/heads/other"),
                                access.revision(),
                                access.commit(
                                        new VcChangeDescription(
                                                VcChangeAuthor.EMPTY, "other branch")));
                    }
        }
                VcRevision.Stored second = storage.save(first, document("second"),
                        new ChangeMetadata(UserEmail.EMPTY, "second"));
                resumeProcessing.countDown();
                testRuntime.awaitEvents();
                assertThat(active).containsExactly(first, second);
                subscription.close();
                storage.save(second, document("third"), new ChangeMetadata(UserEmail.EMPTY, "third"));
                testRuntime.awaitEvents();

                assertThat(gateFailed).isFalse();
                assertThat(changes).extracting(OrionDocumentRevision::revision).containsExactly(first, second);
                assertThat(changes).extracting(snapshot -> snapshot.result().valueOrFailure("event document"))
                        .containsExactly(document("first"), document("second"));
            } finally {
                resumeProcessing.countDown();
                subscription.close();
            }
        }
    }

    private static void pauseActivation(CountDownLatch entered, CountDownLatch release, AtomicBoolean failed) {
        entered.countDown();
        try {
            if (!release.await(10, TimeUnit.SECONDS)) failed.set(true);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            failed.set(true);
        }
    }

    private List<VcRevision> recordActivations(
            OrionVersionedConfigurationStorage storage, OrionConfigurationEditor editor) {
        List<VcRevision> active = new CopyOnWriteArrayList<>();
        testRuntime.own(testRuntime.events().subscribe(ConfigurationChanged.class, event -> {
            if (event.storage() == storage) active.add(editor.current().revision());
        }));
        return active;
    }

    @Test
    void activatesQueuedRevisionsInOrderAcrossTwoGitStores() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        OrionVersionedConfigurationStorage writer = gitStorage(provider, ACL_PATH);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean gateFailed = new AtomicBoolean();
        testRuntime.own(testRuntime.events().subscribe(ConfigurationChanged.class, event -> {
            if (event.storage() != storage) return;
            pauseActivation(entered, release, gateFailed);
        }));
        OrionConfigurationEditor editor = editor(storage);
        testRuntime.own(editor::onStop);
        editor.onStart();
        List<VcRevision> active = recordActivations(storage, editor);
        VcRevision.Stored first = writer.save(new VcRevision.Absent(), document("first"), ChangeMetadata.EMPTY);
        VcRevision.Stored second;
        VcRevision.Stored third;
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            second = storage.save(first, document("second"), ChangeMetadata.EMPTY);
            third = writer.save(second, document("third"), ChangeMetadata.EMPTY);
            assertThat(editor.isInitialized()).isFalse();
        } finally {
            release.countDown();
        }
        testRuntime.awaitEvents();
        assertThat(gateFailed).isFalse();
        assertThat(active).containsExactly(first, second, third);
        assertThat(editor.current().revision()).isEqualTo(third);
    }

    @Test
    void rejectsAnEditAgainstTheActiveRevisionWhenTheStoredFileIsInvalid() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        VcRevision.Stored initial = storage.save(new VcRevision.Absent(), document("initial"), ChangeMetadata.EMPTY);
        OrionConfigurationEditor editor = editor(storage);
        testRuntime.own(editor::onStop);
        editor.onStart();
        NativeGitRepository repository = provider.find("internal/configuration").valueOrFailure("repository");
        VcRevision.Ref branch = repository.ref("refs/heads/configuration");
        VcRevision.Stored invalid;
        try (GitFileAccess files = repository.files().open(repository.index().resolve(branch))) {
            files.write(ACL_PATH, "<broken".getBytes(StandardCharsets.UTF_8));
            invalid = files.commit(VcChangeDescription.EMPTY);
            repository.refUpdate(branch, files.revision(), invalid);
        }
        testRuntime.awaitEvents();

        assertThat(editor.current().revision()).isEqualTo(initial);
        assertThatThrownBy(() -> editor.edit(initial, ChangeMetadata.EMPTY))
                .isInstanceOf(OrionConfigurationConcurrentUpdateException.class);

        OrionVersionedConfigurationStorage writer = gitStorage(provider, ACL_PATH);
        VcRevision.Stored fixed = writer.save(invalid, document("fixed"), ChangeMetadata.EMPTY);
        testRuntime.awaitEvents();
        assertThat(editor.current().revision()).isEqualTo(fixed);
        assertThat(editor.current().result().valueOrFailure("active configuration")).isEqualTo(document("fixed"));
    }

    @Test
    void editsActiveRevisionAfterAnUnrelatedCommitAndRejectsAConflictingSave() throws Exception {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        storage.save(new VcRevision.Absent(), document("initial"), ChangeMetadata.EMPTY);
        OrionConfigurationEditor editor = editor(storage);
        testRuntime.own(editor::onStop);
        editor.onStart();
        VcRevision initial = editor.current().revision();
        NativeGitRepository repository = provider.find("internal/configuration").valueOrFailure("repository");
        VcRevision.Ref branch = repository.ref("refs/heads/configuration");
        try (GitFileAccess files = repository.files().open(repository.index().resolve(branch))) {
            files.write("README.md", bytes("independent change"));
            repository.refUpdate(branch, files.revision(), files.commit(VcChangeDescription.EMPTY));
        }
        testRuntime.awaitEvents();
        assertThat(editor.current().revision()).isEqualTo(initial);
        OrionConfigurationModification winner = editor.edit(initial, ChangeMetadata.EMPTY);
        OrionConfigurationModification stale = editor.edit(initial, ChangeMetadata.EMPTY);
        winner.modify(document("winner"));
        winner.apply();
        stale.modify(document("loser"));
        assertThatThrownBy(stale::apply).isInstanceOf(OrionConfigurationConcurrentUpdateException.class);
        assertThat(storage.load().result().valueOrFailure("stored configuration")).isEqualTo(document("winner"));
        try (GitFileAccess files = repository.files().open(repository.index().resolve(branch))) {
            assertThat(files.readBytes("README.md")).isEqualTo(bytes("independent change"));
        }
    }

    @Test
    void staleVersionedSaveCannotOverwriteWinningAclOrUnrelatedFiles(@TempDir Path rootDirectory) throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events());
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        storage.save(
                new VcRevision.Absent(),
                document("version one"),
                new ChangeMetadata(UserEmail.EMPTY, "version one"));
        OrionDocumentRevision stale = storage.load();
        NativeGitRepository repository = provider.find("internal/configuration").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "refs/heads/configuration");
        try (GitFileAccess fileAccess =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/configuration")))) {
            fileAccess.write(ACL_PATH, bytes("version two"));
            fileAccess.write("winner.txt", bytes("winner"));
            repository.refUpdate(
                    repository.ref("refs/heads/configuration"),
                    fileAccess.revision(),
                    fileAccess.commit(
                            new VcChangeDescription(VcChangeAuthor.EMPTY, "version two")));
        }

        String winningVersion = repository.refs().get("refs/heads/configuration");

        assertThatThrownBy(
                        () ->
                                storage.save(
                                        stale.revision(),
                                        document("stale"),
                                        new ChangeMetadata(UserEmail.EMPTY, "stale")))
                .isInstanceOf(OrionConfigurationConcurrentUpdateException.class);

        assertThat(repository.refs().get("refs/heads/configuration")).isEqualTo(winningVersion);
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/configuration")),
                                        file -> file.readBytes(ACL_PATH)))
                .isEqualTo(bytes("version two"));
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/configuration")),
                                        file -> file.readBytes("winner.txt")))
                .isEqualTo(bytes("winner"));
    }

    @Test
    void createsMissingConfigurationAtExistingRevisionKeepingOtherFiles(@TempDir Path rootDirectory)
            throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(rootDirectory, testRuntime.events());
        NativeGitRepository repository = provider.create("internal/configuration").valueOrFailure("repository");
        FileTestSupport.initialize(repository, "refs/heads/configuration");
        try (GitFileAccess fileAccess =
                repository.files().open(repository.index().resolve(repository.ref("refs/heads/configuration")))) {
            fileAccess.write("winner.txt", bytes("winner"));
            repository.refUpdate(
                    repository.ref("refs/heads/configuration"),
                    fileAccess.revision(),
                    fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "winner")));
        }

        OrionVersionedConfigurationStorage storage = resolvedStorage(provider, ACL_PATH);

        storage.save(
                repository.index().resolve(new VcRevision.Ref("refs/heads/configuration")),
                document("created"),
                new ChangeMetadata(UserEmail.EMPTY, "created"));

        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/configuration")),
                                        file -> file.readBytes(ACL_PATH)))
                .isEqualTo(bytes("created"));
        assertThat(
                        repository
                                .files()
                                .<byte[], Exception>read(
                                        repository.index().resolve(repository.ref("refs/heads/configuration")),
                                        file -> file.readBytes("winner.txt")))
                .isEqualTo(bytes("winner"));
    }

    @Test
    void failsWhenTheStorageRevisionCannotBeDetermined() {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(testRuntime.events());
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        provider.close();

        assertThatThrownBy(storage::load)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Repository provider is closed");
    }

    @Test
    void loadsThroughProviderReadOperation(@TempDir Path rootDirectory) throws Exception {
        RecordingProvider provider =
                new RecordingProvider(
                        pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.file(
                                rootDirectory, testRuntime.events()));
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);
        {
            NativeGitRepository modifiedRepository = provider.find("internal/configuration").valueOrFailure("repository");
            FileTestSupport.initialize(modifiedRepository, "refs/heads/configuration");
            try (GitFileAccess fileAccess =
                    modifiedRepository
                            .files()
                            .open(modifiedRepository.index().resolve(modifiedRepository.ref("refs/heads/configuration")))) {
                fileAccess.write(ACL_PATH, bytes("provider acl"));
                modifiedRepository.refUpdate(
                        modifiedRepository.ref("refs/heads/configuration"),
                        fileAccess.revision(),
                        fileAccess.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "seed")));
            }
        }

        OrionDocumentRevision snapshot = storage.load();

        assertThat(provider.reads).hasValue(2);
        assertThat(snapshot.result()
                .valueOrFailure("Cannot read configuration document")).isEqualTo(document("provider acl"));
    }

    @Test
    void savesConfiguredRefThroughProviderOperation(@TempDir Path rootDirectory) {
        RecordingProvider provider =
                new RecordingProvider(
                        pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend.file(
                                rootDirectory, testRuntime.events()));
        OrionVersionedConfigurationStorage storage = preparedStorage(provider);

        storage.save(
                new VcRevision.Absent(),
                document("provider acl"),
                new ChangeMetadata(UserEmail.EMPTY, "provider ACL"));

        assertThat(provider.saves).hasValue(1);
        assertThat(provider.find("internal/configuration").valueOrFailure("repository").refs())
                .containsKey("refs/heads/configuration");
    }

    private static BootstrapConfigurationSourceConfig config() {
        BootstrapConfigurationSourceConfig config = new BootstrapConfigurationSourceConfig();
        config.setLocation("local:internal/configuration");
        config.setRef("refs/heads/configuration");
        config.setPath(ACL_PATH);
        return config;
    }

    private OrionVersionedConfigurationStorage preparedStorage(
            NativeGitRepositoryProvider provider) {
        if (!provider.exists("internal/configuration")) {
            provider.create("internal/configuration").valueOrFailure("repository");
        }
        return resolvedStorage(provider, ACL_PATH);
    }

    private OrionVersionedConfigurationStorage resolvedStorage(
            NativeGitRepositoryProvider provider, String path) {
        testRuntime.own(provider);
        return gitStorage(provider, path);
    }

    private OrionVersionedConfigurationStorage gitStorage(NativeGitRepositoryProvider provider, String path) {
        BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(new GitBlobStorage(
                new GitFileEvents(
                new GitFile(
                    provider,
                    "internal/configuration",
                    "refs/heads/configuration",
                    path))), testRuntime.unstartedEvents());
        testRuntime.own(storage);
        return storage;
    }

    private static OrionDocument document(String name) {
        OrionDocument.Organization organization = new OrionDocument.Organization(new OrganizationId("fixture"),
                name, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
        return new OrionDocument(
                new OrionDocument.SystemConfiguration(new AccessControl()), List.of(organization));
    }

    private static byte[] bytes(String value) {
        try (java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            OrionDocumentCodec.write(document(value), output);
            return output.toByteArray();
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }

    private static final class RecordingProvider extends NativeGitRepositoryProvider {
        private final AtomicInteger reads = new AtomicInteger();
        private final AtomicInteger saves = new AtomicInteger();

        private RecordingProvider(pro.deta.orion.git.nativestorage.NativeGitRepositoryBackend backend) {
            super(backend);
        }

        @Override
        public Result<NativeGitRepository> openForRead(String repositoryName) {
            reads.incrementAndGet();
            return super.openForRead(repositoryName);
        }

        @Override
        public Result<NativeGitRepository> openForWrite(String repositoryName) {
            saves.incrementAndGet();
            return super.openForWrite(repositoryName);
        }
    }
}
