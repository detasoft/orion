package pro.deta.orion.git.nativestorage;

import org.junit.jupiter.api.Test;
import pro.deta.orion.git.parser.v2.GitPackWriter;
import pro.deta.orion.git.parser.v2.GitReader;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.index.RefSelection;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.read.GitPackRead;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.git.parser.v2.storage.GitStorageApi;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;
import pro.deta.orion.git.parser.v2.storage.shared.PackHandle;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NativeGitRepositoryPackIngestionTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @Test
    void pendingObjectIsPrivateUntilPublishAndInputStopsAtDeclaredSize() throws Exception {
        try (NativeGitRepository repository = new NativeGitRepository("project.git", new InMemoryStorage(),
                new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events());
             BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(new byte[]{1, 2}));
             GitPackWriter pack = repository.newPack()) {
            ObjectId id = pack.add(GitObjectType.BLOB, 1, input);
            assertThat(input.readUnsignedByte()).isEqualTo(2);
            assertThat(repository.readObject(id)).isEmpty();
            assertThat(pack.<Integer>read(id, (type, size, base, bytes) -> bytes.readUnsignedByte())).contains(1);
            pack.publish();
            try (GitReader reader = repository.openReader()) {
                assertThat(reader.<Integer>read(id, (type, size, base, bytes) -> bytes.readUnsignedByte())).contains(1);
            }
            assertThatThrownBy(pack::publish).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void rejectsUnsupportedPackFormatBeforeWritingBytes() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        InMemoryIndex index = new InMemoryIndex(new RefId("refs/heads/main"), GitHashAlgorithm.SHA256);
        try (GitPackWriter pack = new GitPackWriter(storage, index)) {
            assertThatThrownBy(() -> pack.add(GitObjectType.BLOB, new byte[]{1}))
                    .isInstanceOf(IOException.class).hasMessageContaining("SHA-1");
            Set<PackId> packs = storage.withAccess(GitStorageAccess::packIds);
            assertThat(packs).isEmpty();
        }
    }

    @Test
    void abandoningAPackReleasesItsBytesAndIndex() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        InMemoryIndex index = new InMemoryIndex(new RefId("refs/heads/main"));
        try (NativeGitRepository repository = new NativeGitRepository(
                "project.git", storage, index, testRuntime.events())) {
            ObjectId id;
            try (GitPackWriter pack = repository.newPack()) {
                id = pack.add(GitObjectType.BLOB, new byte[]{3});
            }
            assertThat(repository.readObject(id)).isEmpty();
            assertThat(index.activeAccesses()).isEmpty();
            Set<PackId> packs = storage.withAccess(GitStorageAccess::packIds);
            assertThat(packs).isEmpty();
        }
    }

    @Test
    void retryPublicationRegistersItsPackBeforeCheckingStoredBytes() throws Exception {
        InMemoryIndex index = new InMemoryIndex(new RefId("refs/heads/main"));
        TrackingStorage storage = new TrackingStorage(index);
        storage.missing = true;
        PackId id = PackId.create();
        PackMetadata pack = new PackMetadata(id, new PackChecksum("a".repeat(40)), id.toString(), 1, 36);
        try (NativeGitRepository repository = new NativeGitRepository(
                "project.git", storage, index, testRuntime.events())) {
            assertThatThrownBy(() -> repository.publishPack(pack)).isInstanceOf(IOException.class)
                    .hasMessageContaining("Cannot publish missing pack");
            assertThat(storage.checked).isTrue();
            assertThat(index.activeAccesses()).isEmpty();
        }
    }

    @Test
    void missingPackCannotPublishItsIndexAndAccessRemainsOpenUntilStorageCheck() throws Exception {
        InMemoryIndex index = new InMemoryIndex(new RefId("refs/heads/main"));
        TrackingStorage storage = new TrackingStorage(index);
        storage.missing = true;
        try (NativeGitRepository repository = new NativeGitRepository(
                "project.git", storage, index, testRuntime.events())) {
            byte[] bytes = preparedPack();
            try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
                assertThatThrownBy(() -> repository.ingestAndPublish(input)).isInstanceOf(IOException.class)
                        .hasMessageContaining("Cannot publish missing pack");
                assertThat(storage.checked).isTrue();
                assertThat(index.activeAccesses()).isEmpty();
                repository.index().withAccess(access1 -> {
                    assertThat(access1.packs()).isEmpty();
                    assertThat(access1.snapshotRefs(new RefSelection.All()).refs()).isEmpty();
                    return null;
                });
            }
        }
    }

    @Test
    void independentIngestionsPublishDistinctPacksWithTheSameChecksum() throws Exception {
        InMemoryStorage storage = new InMemoryStorage();
        try (NativeGitRepository repository = new NativeGitRepository(
                "project.git", storage, new InMemoryIndex(new RefId("refs/heads/main")), testRuntime.events())) {
            byte[] bytes = preparedPack();
            try (BufferedByteInputV2 firstInput = new BufferedByteInputV2(new ByteArrayInputStream(bytes));
                 BufferedByteInputV2 secondInput = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
                PackMetadata first = repository.ingestAndPublish(firstInput);
                PackMetadata second = repository.ingestAndPublish(secondInput);
                assertThat(first).isNotSameAs(second);
                repository.index().withAccess(access2 -> {
                    assertThat(access2.packs()).containsExactlyInAnyOrder(first, second);
                    assertThat(first.packId()).isNotEqualTo(second.packId());
                    assertThat(first.packChecksum()).isEqualTo(second.packChecksum());
                    return null;
                });
            }
        }
    }
    private static byte[] preparedPack() throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (pro.deta.orion.git.parser.v2.pack.PackWriter writer =
                     new pro.deta.orion.git.parser.v2.pack.PackWriter(new OutputStreamBufferedByteOutput(output), 1);
             BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(new byte[]{1}))) {
            writer.writeObject(pro.deta.orion.git.parser.v2.data.GitObjectType.BLOB, 1, input);
            writer.finish();
        }
        return output.toByteArray();
    }

    private static final class TrackingStorage implements GitStorageApi {
        private final InMemoryStorage bytes = new InMemoryStorage();
        private final InMemoryIndex index;
        private boolean missing;
        private boolean checked;

        private TrackingStorage(InMemoryIndex index) {
            this.index = index;
        }

        @Override
        public GitStorageAccess createAccess() throws IOException {
            GitStorageAccess access = bytes.createAccess();
            return new GitStorageAccess() {
                public PackHandle newPack(PackId packId) throws IOException {
                    return access.newPack(packId);
                }
                public <R> R readPack(PackId packId, long offset, long length, GitPackRead<R> reader)
                        throws IOException {
                    return access.readPack(packId, offset, length, reader);
                }
                public boolean exists(PackId packId) throws IOException {
                    assertThat(index.activeAccesses()).anySatisfy(active -> assertThat(active.packId()).contains(packId));
                    checked = true;
                    return !missing && access.exists(packId);
                }
                public Set<PackId> packIds() throws IOException { return access.packIds(); }
                public void apply() throws IOException { access.apply(); }
                public void discard() throws IOException { access.discard(); }
            };
        }

        @Override
        public void close() {
            bytes.close();
        }
    }
}
