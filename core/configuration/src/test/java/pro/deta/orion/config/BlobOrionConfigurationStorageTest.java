package pro.deta.orion.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.internal.ChangeMetadata;
import pro.deta.orion.keymaterial.KeySpec;
import pro.deta.orion.keymaterial.TlsMaterialConfiguration;
import pro.deta.orion.keymaterial.TlsClientAuthentication;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialCodec;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.KeyMaterialRepository;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.schema.acl.User;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.schema.orion.OrionDocumentCodec;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.storage.BlobStorage;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.storage.LocalBlobStorage;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.CertUtils;
import pro.deta.orion.util.Result;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcModificationException;
import pro.deta.orion.util.VcResourceModified;
import pro.deta.orion.util.VcRevision;

import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.security.KeyPair;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BlobOrionConfigurationStorageTest {
    @ParameterizedTest
    @ValueSource(strings = {"<orion", "<orion schemaVersion=\"999\"/>", "<orion schemaVersion=\"2\"/>"})
    void reportsUnreadableDocumentsAsInvalidContent(String xml) {
        try (OrionTestRuntime runtime = new OrionTestRuntime();
             BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(
                     new InMemoryBlobStorage(xml.getBytes(StandardCharsets.UTF_8), true, runtime.events()),
                     runtime.events())) {
            OrionDocumentRevision snapshot = storage.load();
            assertThat(snapshot.revision()).isEqualTo(new VcRevision.Stored("1"));
            assertThat(snapshot.result()).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.INVALID_CONTENT));
            OrionConfigurationEditor editor =
                    new OrionConfigurationEditor(storage, new OrionKeyMaterial(), runtime.events());
            assertThat(editor.status().validation()).isEqualTo("invalid");
            assertThat(editor.status().storedRevision()).contains("1");
            assertThat(editor.status().activeRevision()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesConfiguredVersionOnAclSaveAfterRotation(boolean pinned) throws Exception {
        String identity = pinned ? "<identity alias=\"web\" version=\"1\"/>" : "<identity alias=\"web\"/>";
        String xml = """
                <orion schemaVersion="2"><system>
                <accessControl><users/><roles/><grants/></accessControl>
                <https><enabled>false</enabled><port>8443</port>%s</https>
                </system><organizations/></orion>
                """.formatted(identity);
        try (OrionTestRuntime runtime = new OrionTestRuntime();
             KeyMaterialOptions options = KeyMaterialOptions.pkcs12("test-password".toCharArray());
             OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                     new InMemoryBlobStorage(runtime.events()), new KeyMaterialCodec(options), runtime.events()))) {
            InMemoryBlobStorage source = new InMemoryBlobStorage(xml.getBytes(StandardCharsets.UTF_8), false,
                    runtime.events());
            try (BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(source, runtime.events())) {
                KeyMaterialId first = material.generate("web", KeySpec.of(
                        Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA, 2048));
                OrionConfigurationEditor editor = new OrionConfigurationEditor(storage, material, runtime.events());
                runtime.own(editor::onStop);
                editor.onStart();
                CertUtils.PrivateKeyWithCerts next = CertUtils.generateSelfSignedCertificate();
                KeyPair pair = new KeyPair(next.getX509Certificates()[0].getPublicKey(), next.getPrivateKey());
                TlsMaterialConfiguration tls = new TlsMaterialConfiguration(first, Optional.empty(),
                        List.of(), TlsClientAuthentication.DISABLED);
                KeyMaterialId rotated = material.certificateIdentity(tls)
                        .rotate(pair, List.of(next.getX509Certificates()), Optional.empty())
                        .configuration().identity();
                assertThat(rotated).isEqualTo(new KeyMaterialId("web", 2));
                assertThat(editor.current().result().valueOrFailure("configured")
                        .system().https().orElseThrow().identity()).contains(new KeyMaterialId("web", pinned ? 1 : 0));
                OrionConfigurationModification edit = editor.edit(editor.current(), ChangeMetadata.EMPTY);
                User user = new User("alice", null, null, null, List.of(), List.of(), List.of());
                edit.update(doc -> doc.replaceAccessControl(new AccessControl(List.of(user), List.of(), List.of())));
                edit.apply();
                runtime.awaitEvents();
                String saved = new String(source.readBytes(new VcRevision.Latest()), StandardCharsets.UTF_8);
                assertThat(saved).contains("<identity alias=\"web\" version=\"" + (pinned ? 1 : 0) + "\"/>",
                        "<user id=\"alice\"");
            }
        }
    }

    @Test
    void retainsLastValidDocumentAndRecoversAfterMalformedContent() throws IOException {
        try (OrionTestRuntime runtime = new OrionTestRuntime()) {
            InMemoryBlobStorage source = new InMemoryBlobStorage(validXml(), false, runtime.events());
            try (BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(source, runtime.events())) {
                OrionConfigurationEditor editor =
                        new OrionConfigurationEditor(storage, new OrionKeyMaterial(), runtime.events());
                runtime.own(editor::onStop);
                editor.onStart();
                OrionDocumentRevision initial = editor.current();
                assertThat(source.applied()).isEqualTo(initial.revision());
                List<VcRevision> observed = new ArrayList<>();
                runtime.own(editor.onRevision(() -> observed.add(source.applied()))::close);
                VcRevision.Stored invalid = write(source, "<orion".getBytes(StandardCharsets.UTF_8));
                runtime.awaitEvents();
                assertThat(editor.current()).isSameAs(initial);
                assertThat(editor.status().storedRevision()).contains(invalid.value());
                assertThat(editor.status().activeRevision()).contains("1");
                assertThat(editor.status().validation()).isEqualTo("invalid");

                String missingKey = """
                        <orion schemaVersion="2"><system>
                        <accessControl><users/><roles/><grants/></accessControl>
                        <https><enabled>false</enabled><port>8443</port><identity alias="missing"/></https>
                        </system><organizations/></orion>
                        """;
                VcRevision.Stored rejected = write(source, missingKey.getBytes(StandardCharsets.UTF_8));
                runtime.awaitEvents();
                assertThat(storage.load().result()).isInstanceOf(Result.Success.class);
                assertThat(editor.status().storedRevision()).contains(rejected.value());
                assertThat(editor.status().validation()).isEqualTo("invalid");
                assertThat(source.applied()).isEqualTo(initial.revision());

                VcRevision.Stored repaired = write(source, validXml());
                runtime.awaitEvents();
                assertThat(editor.current().revision()).isEqualTo(repaired);
                assertThat(source.applied()).isEqualTo(repaired);
                assertThat(observed).containsExactly(repaired);
                assertThat(editor.status().storedRevision()).contains(repaired.value());
                assertThat(editor.status().activeRevision()).contains(repaired.value());
                assertThat(editor.status().validation()).isEqualTo("valid");
            }
        }
    }

    @Test
    void activatesTheRevisionFromADelayedNotification() throws IOException {
        try (OrionTestRuntime runtime = new OrionTestRuntime()) {
            InMemoryBlobStorage source = new InMemoryBlobStorage(validXml(), false, runtime.events());
            try (BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(source, runtime.events())) {
                OrionConfigurationEditor editor =
                        new OrionConfigurationEditor(storage, new OrionKeyMaterial(), runtime.events());
                runtime.own(editor::onStop);
                editor.onStart();
                VcRevision initial = editor.current().revision();
                VcRevision.Stored older = write(source, validXml());
                VcRevision.Stored latest = write(source, validXml());
                runtime.awaitEvents();
                assertThat(editor.current().revision()).isEqualTo(latest);

                java.util.UUID other = java.util.UUID.randomUUID();
                runtime.events().publishAndWait(other, new VcResourceModified(other, initial, older));
                assertThat(editor.current().revision()).isEqualTo(latest);

                runtime.events().publishAndWait(source.id(),
                        new VcResourceModified(source.id(), initial, older));

                assertThat(editor.current().revision()).isEqualTo(older);
                assertThat(source.applied()).isEqualTo(older);
            }
        }
    }

    @Test
    void reportsAWriteFromAReplacedLocalRevisionAsAConflict(@TempDir Path directory) throws IOException {
        Path path = directory.resolve("orion.xml");
        try (OrionTestRuntime runtime = new OrionTestRuntime()) {
            LocalBlobStorage source = new LocalBlobStorage(path, runtime.events());
            try (BlobStorage.BlobStorageOperations created = source.open(new VcRevision.Latest())) {
                created.write(validXml());
                created.commit(VcChangeDescription.EMPTY);
            }
            try (BlobOrionConfigurationStorage storage =
                    new BlobOrionConfigurationStorage(source, runtime.events())) {
                OrionConfigurationEditor editor =
                        new OrionConfigurationEditor(storage, new OrionKeyMaterial(), runtime.events());
                runtime.own(editor::onStop);
                editor.onStart();
                VcRevision accepted = editor.current().revision();
                OrionConfigurationModification modification = editor.edit(accepted, ChangeMetadata.EMPTY);
                LocalBlobStorage other = new LocalBlobStorage(path, runtime.events());
                VcRevision.Stored replaced;
                try (BlobStorage.BlobStorageOperations replacement = other.open(new VcRevision.Latest())) {
                    replacement.write((new String(validXml(), StandardCharsets.UTF_8) + "\n")
                            .getBytes(StandardCharsets.UTF_8));
                    replaced = replacement.commit(VcChangeDescription.EMPTY);
                }

                assertThatThrownBy(modification::apply)
                        .isInstanceOf(OrionConfigurationConcurrentUpdateException.class)
                        .cause().isInstanceOfSatisfying(VcModificationException.class, conflict -> {
                            assertThat(conflict.expectedRevision()).isEqualTo(accepted);
                            assertThat(conflict.actualRevision()).isEqualTo(replaced);
                        });
                assertThat(other.isCurrent(replaced)).isTrue();
            }
        }
    }

    @Test
    void missingSourceRemainsUnavailable() {
        try (OrionTestRuntime runtime = new OrionTestRuntime();
             BlobOrionConfigurationStorage storage = new BlobOrionConfigurationStorage(
                     new InMemoryBlobStorage(runtime.events()), runtime.events())) {
            assertThat(storage.load().result()).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.NOT_FOUND));
            OrionConfigurationEditor editor =
                    new OrionConfigurationEditor(storage, new OrionKeyMaterial(), runtime.events());
            assertThat(editor.status().validation()).isEqualTo("unavailable");
            assertThat(editor.status().storedRevision()).isEmpty();
        }
    }

    @Test
    void sourceReadFailureRemainsUnavailable() {
        try (OrionTestRuntime runtime = new OrionTestRuntime();
             BlobOrionConfigurationStorage storage =
                     new BlobOrionConfigurationStorage(new UnreadableBlob(runtime.events()), runtime.events())) {
            assertThat(storage.load().result()).isInstanceOfSatisfying(Result.Failure.class,
                    failure -> assertThat(failure.code()).isEqualTo(Result.FailureCode.GENERAL));
            OrionConfigurationEditor editor =
                    new OrionConfigurationEditor(storage, new OrionKeyMaterial(), runtime.events());
            assertThat(editor.status().validation()).isEqualTo("unavailable");
            assertThat(editor.status().storedRevision()).contains("unreadable");
        }
    }

    private static byte[] validXml() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        OrionDocumentCodec.write(OrionDocument.withAccessControl(new AccessControl()), output);
        return output.toByteArray();
    }

    private static VcRevision.Stored write(InMemoryBlobStorage source, byte[] content) throws IOException {
        try (BlobStorage.BlobStorageOperations operation = source.open(new VcRevision.Latest())) {
            operation.write(content);
            return operation.commit(VcChangeDescription.EMPTY);
        }
    }

    private static final class UnreadableBlob extends BlobStorage {
        private UnreadableBlob(OrionEventManager events) {
            super(events);
        }

        @Override
        protected BlobStorageOperations openRevision(VcRevision.ReadTarget target) {
            return new BlobStorageOperations(new VcRevision.Stored("unreadable")) {
                @Override
                public byte[] readContent() {
                    throw new UncheckedIOException(new IOException("Source read failed"));
                }

                @Override
                public void write(byte[] bytes) {
                    throw new UnsupportedOperationException();
                }

                @Override
                protected VcRevision.Stored commitChanges(VcChangeDescription description) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public void close() {}
            };
        }
    }
}
