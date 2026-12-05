package pro.deta.orion.git.parser.v2.pack;

import pro.deta.orion.git.parser.v2.id.RefId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.PackId;
import pro.deta.orion.git.parser.v2.index.GitIndexAccess;
import pro.deta.orion.git.parser.v2.index.IndexedObject;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.local.LocalGitIndex;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.read.GitObjectRead;
import pro.deta.orion.git.parser.v2.read.GitPackRead;
import pro.deta.orion.git.parser.v2.read.ResolvedGitObjectRead;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.git.parser.v2.storage.local.LocalGitStorage;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;
import pro.deta.orion.git.parser.v2.storage.shared.PackHandle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static pro.deta.orion.git.parser.v2.pack.PackTestData.*;

class GitPackObjectResolverTest {
    private static final RefId MAIN = new RefId("refs/heads/main");
    GitPackObjectResolverTest() throws java.io.IOException {}

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"false, 2", "true, 2", "false, 3", "true, 3"})
    void resolvesForwardReferencesBranchesAndOffsetDeltasWithoutChangingCompressedBytes(boolean memory, int version)
            throws Exception {
        {
            {
                GitStorageAccess storage = memory ? new InMemoryStorage().createAccess()
                        : new LocalGitStorage(directory).createAccess();
                try {
                GitIndexAccess index = memory
                        ? new InMemoryIndex(MAIN).createAccess(Optional.of(PackId.create()))
                        : new LocalGitIndex(directory, MAIN).createAccess(Optional.of(PackId.create()));
                try {
                        ObjectId first = objectId(GitObjectType.BLOB, new byte[]{1});
                        ObjectId second = objectId(GitObjectType.BLOB, new byte[]{2});
                        byte[] forward = delta(second, new byte[]{1, 1, 1, 3});
                        byte[] offset = join(PackEntryWriter.objectHeader(GitObjectType.OFS_DELTA, 4),
                                new byte[]{(byte) forward.length}, compressed(new byte[]{1, 1, 1, 4}));
                        byte[] source = pack(version, forward, offset, delta(second, new byte[]{1, 1, 1, 5}),
                                delta(first, new byte[]{1, 1, 1, 2}), blob(new byte[]{1}));
                        PackMetadata completed = publish(source, storage, index);
                        assertThat(completed.objectCount()).isEqualTo(5);
                        IndexedObject stored = index.objects(completed.packId()).getFirst();
                        assertThat(GitObjectRead.<byte[]>read(storage, stored,
                                (type, size, base, input) -> input.newInputStream().readAllBytes()))
                                .containsExactly(compressed(new byte[]{1, 1, 1, 3}));
                        for (byte value = 1; value <= 5; value++) {
                            byte expected = value;
                            assertThat(GitObjectRead.read(storage, index, objectId(GitObjectType.BLOB, new byte[]{value}),
                                    new ResolvedGitObjectRead<>(storage, index,
                                            (type, size, base, input) -> input.readBytes((int) size))))
                                    .hasValueSatisfying(content -> assertThat(content).containsExactly(expected));
                        }
                        {
                            {
                                GitStorageAccess replay = new InMemoryStorage().createAccess();
                                try {
                                    new InMemoryIndex(MAIN).withAccess(Optional.of(PackId.create()), replayIndex -> {
                                        PackMetadata copy = publish(bytes(completed, storage, index), replay, replayIndex);
                                        assertThat(copy.packChecksum()).isEqualTo(completed.packChecksum());
                                        assertThat(copy.objectCount()).isEqualTo(5);
                                        return null;
                                    });
                                } finally {
                                    replay.discard();
                                }
                            }
                        }
                    } finally {
                        index.discard();
                    }
                } finally {
                    storage.discard();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void completesThinPackWithExternalBaseAndPersistsIt(int version) throws Exception {
        {
            {
                GitStorageAccess storage = new LocalGitStorage(directory).createAccess();
                try {
                    LocalGitIndex owner = new LocalGitIndex(directory, MAIN);
                    owner.withAccess(Optional.of(PackId.create()), index -> {
                        ObjectId base = store(storage, owner, GitObjectType.BLOB, new byte[]{1});
                        byte[] source = pack(version, delta(base, new byte[]{1, 1, 1, 2}));
                        PackMetadata completed = publish(source, storage, index);
                        assertThat(completed.objectCount()).isEqualTo(2);
                        {
                            {
                                GitStorageAccess copy = new InMemoryStorage().createAccess();
                                try {
                                GitIndexAccess copyIndex = new InMemoryIndex(MAIN).createAccess(Optional.of(PackId.create()));
                                try {
                                        publish(bytes(completed, storage, index), copy, copyIndex);
                                        assertThat(GitObjectRead.read(copy, copyIndex, objectId(GitObjectType.BLOB, new byte[]{2}),
                                                new ResolvedGitObjectRead<>(copy, copyIndex,
                                                        (type, size, unused, input) -> input.readBytes((int) size))))
                                                .hasValueSatisfying(content -> assertThat(content).containsExactly((byte) 2));
                                    } finally {
                                        copyIndex.discard();
                                    }
                                } finally {
                                    copy.discard();
                                }
                            }
                        }
                        return null;
                    });
                } finally {
                    storage.discard();
                }
            }
        }
    }

    @Test
    void rejectsSelfReferencingDeltaEvenWhenItsContentCanBeResolvedExternally() throws Exception {
        {
            {
                GitStorageAccess storage = new InMemoryStorage().createAccess();
                try {
                    InMemoryIndex owner = new InMemoryIndex(MAIN);
                    owner.withAccess(Optional.of(PackId.create()), index -> {
                        ObjectId base = store(storage, owner, GitObjectType.BLOB, new byte[]{1});
                        List<PackMetadata> before = index.packs();
                        byte[] source = pack(delta(base, new byte[]{1, 1, (byte) 0x90, 1}));
                        assertThatThrownBy(() -> ingest(source, storage, index))
                                .isInstanceOf(IOException.class).hasMessageContaining("cycle");
                        assertThat(index.packs()).isEqualTo(before);
                        return null;
                    });
                } finally {
                    storage.discard();
                }
            }
        }
    }

    @Test
    void doesNotAppendAPublishedBaseThatLaterResolvesInsideThePack() throws Exception {
        {
            {
                GitStorageAccess storage = new InMemoryStorage().createAccess();
                try {
                    InMemoryIndex owner = new InMemoryIndex(MAIN);
                    owner.withAccess(Optional.of(PackId.create()), index -> {
                        ObjectId base = store(storage, owner, GitObjectType.BLOB, new byte[]{2});
                        ObjectId root = objectId(GitObjectType.BLOB, new byte[]{1});
                        byte[] source = pack(delta(base, new byte[]{1, 1, 1, 3}),
                                delta(root, new byte[]{1, 1, 1, 2}), blob(new byte[]{1}));
                        PackMetadata completed = publish(source, storage, index);
                        assertThat(completed.objectCount()).isEqualTo(3);
                        assertThat(bytes(completed, storage, index)).containsExactly(source);
                        return null;
                    });
                } finally {
                    storage.discard();
                }
            }
        }
    }

    @Test
    void resolvesADeepForwardChainWithoutRecursiveCalls() throws Exception {
        {
            {
                GitStorageAccess storage = new InMemoryStorage().createAccess();
                try {
                    new InMemoryIndex(MAIN).withAccess(Optional.of(PackId.create()), index -> {
                        List<byte[]> entries = new ArrayList<>();
                        for (int value = 1100; value > 0; value--) {
                            byte[] previous = {(byte) ((value - 1) >>> 8), (byte) (value - 1)};
                            entries.add(delta(objectId(GitObjectType.BLOB, previous),
                                    new byte[]{2, 2, 2, (byte) (value >>> 8), (byte) value}));
                        }
                        entries.add(blob(new byte[]{0, 0}));
                        byte[] source = pack(entries.toArray(byte[][]::new));
                        PackMetadata completed = assertTimeout(Duration.ofSeconds(30), () -> publish(source, storage, index));
                        assertThat(completed.objectCount()).isEqualTo(1101);
                        assertThat(bytes(completed, storage, index)).containsExactly(source);
                        return null;
                    });
                } finally {
                    storage.discard();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readsDeepForwardChainInLinearWork(boolean memory) throws Exception {
        {
            try (CountingStorage storage = new CountingStorage(
                            memory ? new InMemoryStorage().createAccess() : new LocalGitStorage(directory).createAccess())) {
                GitIndexAccess index = memory
                        ? new InMemoryIndex(MAIN).createAccess(Optional.of(PackId.create()))
                        : new LocalGitIndex(directory, MAIN).createAccess(Optional.of(PackId.create()));
                try {
                    int depth = 1100;
                    List<byte[]> entries = new ArrayList<>();
                    for (int value = depth; value > 0; value--) {
                        byte[] previous = {(byte) ((value - 1) >>> 8), (byte) (value - 1)};
                        entries.add(delta(objectId(GitObjectType.BLOB, previous),
                                new byte[]{2, 2, 2, (byte) (value >>> 8), (byte) value}));
                    }
                    entries.add(blob(new byte[]{0, 0}));
                    byte[] source = pack(entries.toArray(byte[][]::new));
                    long started = System.nanoTime();
                    PackMetadata completed = publish(source, storage, index);
                    System.out.printf("Delta chain: depth=%d, memory=%s, reads=%d, elapsedMs=%d%n",
                            depth, memory, storage.reads, (System.nanoTime() - started) / 1_000_000);
                    assertThat(storage.reads).isLessThanOrEqualTo(3 * depth + 3);
                    assertThat(bytes(completed, storage, index)).containsExactly(source);
                } finally {
                    index.discard();
                }
            }
        }
    }

    @Test
    void reusesTheResolvedBaseAcrossManyBranches() throws Exception {
        {
            try (CountingStorage storage = new CountingStorage(new InMemoryStorage().createAccess())) {
                InMemoryIndex owner = new InMemoryIndex(MAIN);
                owner.withAccess(Optional.of(PackId.create()), index -> {
                    List<byte[]> entries = new ArrayList<>();
                    ObjectId base = objectId(GitObjectType.BLOB, new byte[]{0, 0});
                    entries.add(blob(new byte[]{0, 0}));
                    for (int value = 1; value <= 200; value++) {
                        byte[] content = {(byte) (value >>> 8), (byte) value};
                        entries.add(delta(base, join(new byte[]{2, 2, 2}, content)));
                        base = objectId(GitObjectType.BLOB, content);
                    }
                    for (int value = 201; value <= 300; value++) {
                        entries.add(delta(base, new byte[]{2, 2, 2, (byte) (value >>> 8), (byte) value}));
                    }
                    byte[] source = pack(entries.toArray(byte[][]::new));
                    PackMetadata completed = publish(source, storage, index);
                    assertThat(storage.reads).isLessThanOrEqualTo(3 * entries.size());
                    assertThat(bytes(completed, storage, index)).containsExactly(source);
                    return null;
                });
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {3 * 1024 * 1024, 9 * 1024 * 1024})
    void rereadsEvictedOrOversizedExternalBasesAndProducesSelfContainedPack(int size) throws Exception {
        {
            try (CountingStorage storage = new CountingStorage(new InMemoryStorage().createAccess())) {
                InMemoryIndex owner = new InMemoryIndex(MAIN);
                owner.withAccess(Optional.of(PackId.create()), index -> {
                    List<ObjectId> bases = new ArrayList<>();
                    for (int i = 0; i < 4; i++) {
                        byte[] content = new byte[size];
                        content[0] = (byte) i;
                        bases.add(store(storage, owner, GitObjectType.BLOB, content));
                    }
                    PackId firstPack = index.locations(bases.getFirst()).getFirst().packId();
                    storage.readsByPack.clear();
                    List<byte[]> entries = new ArrayList<>();
                    for (int i = 0; i < 5; i++) {
                        ByteArrayOutputStream instructions = new ByteArrayOutputStream();
                        int remaining = size;
                        while (remaining >= 128) {
                            instructions.write((remaining & 127) | 128);
                            remaining >>>= 7;
                        }
                        instructions.write(remaining);
                        instructions.writeBytes(new byte[]{1, 1, (byte) (10 + i)});
                        entries.add(delta(bases.get(i % 4), instructions.toByteArray()));
                    }
                    PackMetadata completed = publish(pack(entries.toArray(byte[][]::new)), storage, index);
                    assertThat(storage.readsByPack.get(firstPack)).isGreaterThanOrEqualTo(2);
                    assertThat(completed.objectCount()).isEqualTo(9);
                    {
                        {
                            GitStorageAccess replay = new InMemoryStorage().createAccess();
                            try {
                            GitIndexAccess replayIndex = new InMemoryIndex(MAIN).createAccess(Optional.of(PackId.create()));
                            try {
                                    PackMetadata copy = publish(bytes(completed, storage, index), replay, replayIndex);
                                    assertThat(copy.packChecksum()).isEqualTo(completed.packChecksum());
                                    for (int i = 0; i < 5; i++) {
                                        byte[] expected = {(byte) (10 + i)};
                                        assertThat(GitObjectRead.read(replay, replayIndex, objectId(GitObjectType.BLOB, expected),
                                                new ResolvedGitObjectRead<>(replay, replayIndex,
                                                        (type, length, base, input) -> input.readBytes((int) length))))
                                                .hasValueSatisfying(content -> assertThat(content).containsExactly(expected));
                                    }
                                } finally {
                                    replayIndex.discard();
                                }
                            } finally {
                                replay.discard();
                            }
                        }
                    }
                    return null;
                });
            }
        }
    }

    private static final class CountingStorage implements GitStorageAccess, AutoCloseable {
        private final GitStorageAccess backend;
        private int reads;
        private final Map<PackId, Integer> readsByPack = new HashMap<>();

        private CountingStorage(GitStorageAccess backend) {
            this.backend = backend;
        }

        @Override
        public PackHandle newPack(PackId id) throws IOException {
            return backend.newPack(id);
        }

        @Override
        public <R> R readPack(PackId id, long offset, long length, GitPackRead<R> reader) throws IOException {
            reads++;
            readsByPack.merge(id, 1, Integer::sum);
            return backend.readPack(id, offset, length, reader);
        }

        @Override
        public boolean exists(PackId id) throws IOException {
            return backend.exists(id);
        }

        @Override
        public Set<PackId> packIds() throws IOException {
            return backend.packIds();
        }

        @Override
        public void apply() throws IOException {
            backend.apply();
        }

        @Override
        public void discard() throws IOException {
            backend.discard();
        }

        @Override
        public void close() throws IOException {
            discard();
        }
    }

    @Test
    void rejectsInvalidDeltaInstructionsBeforePublication() throws Exception {
        {
            {
                GitStorageAccess storage = new InMemoryStorage().createAccess();
                try {
                    InMemoryIndex owner = new InMemoryIndex(MAIN);
                    owner.withAccess(index -> {
                        byte[][] invalid = {{2, 0}, {1, 1, 0}, {1, 1, 1}, {1, 1, (byte) 0x91, 1, 1},
                                {1, 1, (byte) 0x90, 2}, {1, 1}, {1, 0, 1, 42}, {1, 1, (byte) 0x91}};
                        for (byte[] instructions : invalid) {
                            byte[] source = pack(blob(new byte[]{1}),
                                    delta(objectId(GitObjectType.BLOB, new byte[]{1}), instructions));
                            owner.withAccess(Optional.of(PackId.create()), writer -> {
                                assertThatThrownBy(() -> publish(source, storage, writer)).isInstanceOf(IOException.class);
                                return null;
                            });
                            assertThat(index.packs()).isEmpty();
                        }
                        return null;
                    });
                } finally {
                    storage.discard();
                }
            }
        }
    }

    @Test
    void rejectsMissingBasesCyclesAndDuplicateObjects() throws Exception {
        {
            {
                GitStorageAccess storage = new InMemoryStorage().createAccess();
                try {
                    InMemoryIndex owner = new InMemoryIndex(MAIN);
                    owner.withAccess(index -> {
                        ObjectId absent = objectId(GitObjectType.BLOB, new byte[]{1});
                        ObjectId other = objectId(GitObjectType.BLOB, new byte[]{2});
                        for (byte[] source : new byte[][] {pack(delta(absent, new byte[]{1, 1, 1, 3})),
                                pack(delta(absent, new byte[]{1, 1, 1, 2}), delta(other, new byte[]{1, 1, 1, 1})),
                                pack(blob(new byte[]{1}), blob(new byte[]{1}))}) {
                            owner.withAccess(Optional.of(PackId.create()), writer -> {
                                assertThatThrownBy(() -> publish(source, storage, writer)).isInstanceOf(IOException.class);
                                return null;
                            });
                            assertThat(index.packs()).isEmpty();
                        }
                        return null;
                    });
                } finally {
                    storage.discard();
                }
            }
        }
    }
}
