package pro.deta.orion.config;

import pro.deta.orion.test.integration.git.FileTestSupport;

import pro.deta.orion.git.fileapi.GitFileAccess;

import pro.deta.orion.git.fileapi.GitBlobStorage;

import pro.deta.orion.git.fileapi.GitFile;

import pro.deta.orion.git.fileapi.GitFileEvents;

import pro.deta.orion.util.VcChangeAuthor;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.internal.UserEmail;
import pro.deta.orion.git.nativestorage.NativeGitRepositoryProvider;
import pro.deta.orion.acl.AccessControlAccess;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.internal.ChangeMetadata;
import java.io.ByteArrayOutputStream;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.acl.OrionAccessControlServiceImpl;
import pro.deta.orion.auth.AuthenticationResult;
import pro.deta.orion.auth.SshCredentialUpdateResult;
import pro.deta.orion.crypto.OrionPasswordHashingService;
import pro.deta.orion.keymaterial.SigningMaterialSet;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.acl.RootPasswordReset;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.OrionDocumentCodec;

import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class NativeSshCredentialPersistenceTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path root;

    @Test
    void activatesAndReloadsANewKeyWithoutChangingOtherFiles() throws Exception {
        NativeGitRepositoryProvider provider =
                NativeGitRepositoryProvider.file(root, testRuntime.events());
        NativeGitRepository repository = provider.create("acl").valueOrFailure("create repository");
        OrionVersionedConfigurationStorage storage = new BlobOrionConfigurationStorage(new GitBlobStorage(
                new GitFileEvents(
                new GitFile(
                    provider,
                    "acl",
                    "refs/heads/main",
                    "users.xml"))), testRuntime.unstartedEvents());
        User alice = new User("alice", null, null, "alice@example.test",
                List.of(), List.of(), List.of());
        AccessControl primary = new AccessControl(List.of(alice), List.of(), List.of());
        ByteArrayOutputStream users = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(primary), users);
        ByteArrayOutputStream roles = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(new AccessControl()), roles);
        byte[] unchanged = roles.toByteArray();
        FileTestSupport.initialize(repository, "refs/heads/main");
        try (GitFileAccess access = repository.files().open(repository.index().resolve(repository.ref("refs/heads/main")))) {
            access.write("users.xml", users.toByteArray());
            access.write("roles.xml", unchanged);
            repository.refUpdate(
                    repository.ref("refs/heads/main"),
                    access.revision(),
                    access.commit(new VcChangeDescription(VcChangeAuthor.EMPTY, "seed")));
        }

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair key = generator.generateKeyPair();
        OrionConfigurationEditor editor = new OrionConfigurationEditor(storage,
                pro.deta.orion.keymaterial.OrionKeyMaterial.unavailable(),
                testRuntime.events());
        OrionAccessControlServiceImpl service = service(editor);
        try {
            editor.onStart();
            service.onStart();
            assertThat(service.authenticateSshUser("alice", key.getPublic().getEncoded()))
                    .isInstanceOf(AuthenticationResult.Failure.class);
            AccessControlAccess access =
                    service.createAccess(
                            editor.current().revision(),
                            new ChangeMetadata(
                                    new UserEmail("alice", "alice@example.test"),
                                    "add SSH credentials for alice"));
            try {
                assertThat(access.addSshCredentials("alice", List.of(PublicKeyEntry.toString(key.getPublic()))))
                        .isInstanceOfSatisfying(SshCredentialUpdateResult.Success.class,
                                success -> assertThat(success.changed()).isTrue());
                access.apply();
            } finally {
                access.discard();
            }
            testRuntime.awaitEvents();
            assertThat(service.authenticateSshUser("alice", key.getPublic().getEncoded()))
                    .isInstanceOf(AuthenticationResult.Success.class);
        } finally {
            service.onStop();
            editor.onStop();
        }
        OrionConfigurationEditor reopenedEditor = new OrionConfigurationEditor(
                        new BlobOrionConfigurationStorage(new GitBlobStorage(new GitFileEvents(
                                new GitFile(
                                    NativeGitRepositoryProvider.file(root, testRuntime.events()),
                                    "acl",
                                    "refs/heads/main",
                                    "users.xml"))), testRuntime.unstartedEvents()),
                        pro.deta.orion.keymaterial.OrionKeyMaterial.unavailable(),
                        testRuntime.events());
        OrionAccessControlServiceImpl reopened = service(reopenedEditor);
        try {
            reopenedEditor.onStart();
            reopened.onStart();
            assertThat(reopened.authenticateSshUser("alice", key.getPublic().getEncoded()))
                    .isInstanceOf(AuthenticationResult.Success.class);
            assertThat(
                            repository
                                    .files()
                                    .<byte[], Exception>read(
                                            repository.index().resolve(repository.ref("refs/heads/main")),
                                            file -> file.readBytes("roles.xml")))
                    .containsExactly(unchanged);
        } finally {
            reopened.onStop();
            reopenedEditor.onStop();
        }
    }

    private static OrionAccessControlServiceImpl service(
            OrionConfigurationEditor editor
    ) {
        return new OrionAccessControlServiceImpl(
                new OrionPasswordHashingService(),
                new RootPasswordReset(false),
                OrionKeyMaterial.unavailable(),
                new SigningMaterialSet(new KeyMaterialId("signing", 1), List.of()),
                new BootstrapConfiguration(),
                editor);
    }
}
