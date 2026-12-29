package pro.deta.orion.keymaterial;

import pro.deta.orion.keymaterial.KeyMaterialTestRuntime.TestBlobStorage;

import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcResourceModified;

import pro.deta.orion.util.VcRevision;

import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.read;
import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.write;
import static pro.deta.orion.keymaterial.KeyMaterialTestRuntime.revision;

import pro.deta.orion.storage.InMemoryBlobStorage;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class KeyMaterialRepositoryTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final KeyMaterialTestRuntime runtime = new KeyMaterialTestRuntime();

    @Test
    void delayedNotificationLoadsTheLatestMaterialRevision() throws Exception {
        InMemoryBlobStorage source = new TestBlobStorage(new KeyMaterialTestRuntime().events);
        runtime.events.onStart();
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
                KeyMaterialRepository repository = new KeyMaterialRepository(
                        source, new KeyMaterialCodec(options), runtime.events)) {
            VcRevision initial = new VcRevision.Stored(repository.revision());
            byte[] content = read(source);
            try {
                VcRevision.Stored older = new VcRevision.Stored(write(source, null, content));
                String latest = write(source, null, content);

                java.util.UUID other = java.util.UUID.randomUUID();
                runtime.events.publishAndWait(other, new VcResourceModified(other, initial, older));
                assertThat(new VcRevision.Stored(repository.revision())).isEqualTo(initial);

                runtime.events.publishAndWait(source.id(), new VcResourceModified(source.id(), initial, older));

                assertThat(repository.revision()).isEqualTo(latest);
            } finally {
                Arrays.fill(content, (byte) 0);
            }
        }
    }

    @Test
    void firstCommitPersistsMaterialAndRejectsAnotherCreator() throws Exception {
        InMemoryBlobStorage source = new InMemoryBlobStorage(runtime.events);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
                KeyMaterialRepository repository = new KeyMaterialRepository(
                        source, new KeyMaterialCodec(options), runtime.events)) {
            KeyMaterialChange first = repository.changeIfMissing().orElseThrow();
            KeyMaterialChange stale = repository.changeIfMissing().orElseThrow();
            KeySpec cipher = KeySpec.of(
                    Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER), KeyMaterialAlgorithm.AES, 256);
            assertThat(source.applied()).isEqualTo(new VcRevision.Absent());
            first.generate("first", cipher);
            stale.generate("stale", cipher);
            VcRevision.Stored saved = first.commit();
            assertThat(repository.revision()).isEqualTo(saved.value());
            assertThat(repository.changeIfMissing()).isEmpty();
            assertThatThrownBy(stale::commit)
                    .isInstanceOf(pro.deta.orion.storage.BlobStorageConflictException.class);
            try (KeyMaterialRepository reopened = new KeyMaterialRepository(
                    source, new KeyMaterialCodec(options), runtime.events)) {
                assertThat(reopened.find("first")).isPresent();
                assertThat(reopened.find("stale")).isEmpty();
            }
        }
    }

    @Test
    void usesTheSourceRevisionAsTheModificationBase() throws Exception {
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             KeyMaterialCodec codec = new KeyMaterialCodec(options)) {
            byte[] bytes = codec.encode(codec.create());
            try {
                InMemoryBlobStorage source = new InMemoryBlobStorage(bytes, true, runtime.events);
                String revision = revision(source);
                try (KeyMaterialRepository repository = new KeyMaterialRepository(
                        source, new KeyMaterialCodec(options), runtime.events)) {
                    assertThat(repository.revision()).isEqualTo(revision);
                    assertThat(repository.change().commit()).isEqualTo(new VcRevision.Stored(revision));
                    assertThat(repository.revision()).isEqualTo(revision);
                }
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }
    }

    @Test
    void observesAnUpdateBetweenInitialReadAndEventSubscription() throws Exception {
        KeyMaterialId first = new KeyMaterialId("first", 1);
        KeyMaterialId second = new KeyMaterialId("second", 1);
        InMemoryBlobStorage writerSource = new TestBlobStorage(runtime.events);
        byte[] initial = null;
        byte[] updated = null;
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             OrionKeyMaterial writer = OrionKeyMaterial.open(new KeyMaterialRepository(
                     writerSource, new KeyMaterialCodec(options), runtime.events))) {
            KeySpec signing = KeySpec.of(
                    Set.of(KeyMaterialPurpose.SERVER_SIGNING), KeyMaterialAlgorithm.RSA, 2048);
            writer.generate("first", signing);
            initial = read(writerSource);
            writer.generate("second", signing);
            updated = read(writerSource);
            byte[] nextContent = updated;
            InMemoryBlobStorage readerSource = new TestBlobStorage(runtime.events) {
                private boolean updatedDuringRead;

                @Override
                protected byte[] readSnapshot(BlobStorageOperations operation) {
                    byte[] bytes = operation.readContent();
                    if (!updatedDuringRead) {
                        updatedDuringRead = true;
                        try (BlobStorageOperations update = super.createOperation(
                                assertInstanceOf(VcRevision.Stored.class, operation.revision()))) {
                            update.write(nextContent);
                            update.commit(VcChangeDescription.EMPTY);
                        } catch (java.io.IOException failure) {
                            throw new AssertionError(failure);
                        }
                    }
                    return bytes;
                }
            };
            write(readerSource, null, initial);
            try (OrionKeyMaterial reader = OrionKeyMaterial.open(new KeyMaterialRepository(
                    readerSource, new KeyMaterialCodec(options), runtime.events))) {
                assertThat(reader.revision()).isEqualTo("3");
                assertThat(reader.contains(first)).isTrue();
                assertThat(reader.contains(second)).isTrue();
            }
        } finally {
            if (initial != null) Arrays.fill(initial, (byte) 0);
            if (updated != null) Arrays.fill(updated, (byte) 0);
        }
    }

    @Test
    void repeatsAnExplicitZeroSizeAfterReopeningPkcs12() throws Exception {
        TestBlobStorage source = new TestBlobStorage(runtime.events);
        KeySpec spec = KeySpec.of(Set.of(KeyMaterialPurpose.SSH_HOST), KeyMaterialAlgorithm.EC, 0);
        KeyMaterialId first;
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             OrionKeyMaterial keys = OrionKeyMaterial.open(new KeyMaterialRepository(
                     source, new KeyMaterialCodec(options), runtime.events))) {
            first = keys.generate("host", spec);
        }
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
             OrionKeyMaterial keys = OrionKeyMaterial.open(new KeyMaterialRepository(
                     source, new KeyMaterialCodec(options), runtime.events))) {
            KeyMaterialId next = keys.rotate(first);
            assertThat(next).isEqualTo(new KeyMaterialId("host", 2));
            assertThat(KeySpec.builder(keys.read(next)).build()).isEqualTo(spec);
        }
    }

    @Test
    void preparedChangeKeepsItsSnapshotAndRejectsAStaleCommit() throws Exception {
        TestBlobStorage source = new TestBlobStorage(runtime.events);
        try (KeyMaterialOptions options = KeyMaterialOptions.pkcs12(KeyMaterialTestConstants.password());
                KeyMaterialRepository repository = new KeyMaterialRepository(
                        source, new KeyMaterialCodec(options), runtime.events)) {
            KeySpec cipher = KeySpec.of(
                    Set.of(KeyMaterialPurpose.CONFIGURATION_CIPHER), KeyMaterialAlgorithm.AES, 256);
            KeyMaterialChange reader = repository.change();
            KeyMaterialChange writer = repository.change();
            writer.generate("saved", cipher);
            assertThat(writer.contains("saved")).isTrue();
            assertThat(repository.find("saved")).isEmpty();
            VcRevision.Stored saved = writer.commit();
            assertThat(reader.contains("saved")).isFalse();
            assertThat(repository.find("saved")).isPresent();
            reader.generate("stale", cipher);
            assertThatThrownBy(reader::commit)
                    .isInstanceOf(pro.deta.orion.storage.BlobStorageConflictException.class);
            assertThat(repository.revision()).isEqualTo(saved.value());
            assertThat(repository.find("stale")).isEmpty();
        }
    }
}
