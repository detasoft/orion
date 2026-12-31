package pro.deta.orion.git.sync;

import pro.deta.orion.transport.client.Credentials;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectInserter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.pack.PackWriter;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.OutputStreamBufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmartHttpGitRemoteGatewayClosureTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectsAllHeadsBeforeTrackingOrLivePublicationWhenOneTreeIsMissing(boolean attach) throws Exception {
        Entry tree = new Entry(GitObjectType.TREE, new byte[0]);
        Entry old = commit(tree.id(), "old");
        Entry complete = commit(tree.id(), "new");
        Entry incomplete = commit("f".repeat(40), "missing tree");
        try (NativeGitRepository repository = repository()) {
            persist(repository, pack(tree, old));
            repository.updateRef(RefUpdate.fromWire("refs/remotes/upstream/main", "0".repeat(40), old.id()));
            repository.updateRef(RefUpdate.fromWire("refs/remotes/upstream/release", "0".repeat(40), old.id()));
            Map<String, String> before = repository.refs();
            try (SmartHttpGitRemoteGateway gateway = gateway(Map.of(
                    "refs/heads/main", complete.id(), "refs/heads/release", incomplete.id(),
                    "refs/heads/alias", complete.id()), pack(complete, incomplete))) {
                ThrowingCallable operation;
                if (attach) {
                    GitAttachment attachment = new GitAttachment(repository, gateway, new GitCommitRelationships() {
                        @Override
                        public boolean isAncestor(String ancestor, String descendant) {
                            throw new AssertionError("incomplete fetch must not reach planning");
                        }

                        @Override
                        public Optional<String> mergeBase(String first, String second) {
                            throw new AssertionError("incomplete fetch must not reach planning");
                        }
                    });
                    operation = attachment::attach;
                } else {
                    operation = () -> gateway.fetchHeads(repository);
                }
                assertThatThrownBy(operation).isInstanceOf(GitRemoteException.class)
                        .hasMessage("Remote Git complete object validation failed");
                assertThat(repository.refs()).containsExactlyInAnyOrderEntriesOf(before);
            }
        }
    }

    @Test
    void validatesAgainstExistingLocalObjectsAndPublishesEveryHead() throws Exception {
        Entry tree = new Entry(GitObjectType.TREE, new byte[0]);
        Entry commit = commit(tree.id(), "local tree");
        try (NativeGitRepository repository = repository()) {
            persist(repository, pack(tree));
            Map<String, String> heads = Map.of("refs/heads/main", commit.id(), "refs/heads/alias", commit.id());
            try (SmartHttpGitRemoteGateway gateway = gateway(heads, pack(commit))) {
                assertThat(gateway.fetchHeads(repository).heads()).isEqualTo(heads);
                assertThat(repository.refs()).containsExactlyInAnyOrderEntriesOf(Map.of(
                        "refs/remotes/upstream/main", commit.id(), "refs/remotes/upstream/alias", commit.id()));
            }
        }
    }

    private NativeGitRepository repository() {
        return NativeGitRepository.createInMemory(RepositoryName.parse("project"), testRuntime.events());
    }

    private static Entry commit(String tree, String message) {
        return new Entry(GitObjectType.COMMIT, ("tree " + tree + "\n\n" + message + "\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    private static void persist(NativeGitRepository repository, byte[] bytes) throws IOException {
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
            repository.ingestAndPublish(input);
        }
    }

    private static byte[] pack(Entry... entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PackWriter writer = new PackWriter(new OutputStreamBufferedByteOutput(bytes), entries.length)) {
            for (Entry entry : entries) {
                try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(entry.content()))) {
                    writer.writeObject(entry.type(), entry.content().length, input);
                }
            }
            writer.finish();
        }
        return bytes.toByteArray();
    }

    private static SmartHttpGitRemoteGateway gateway(Map<String, String> heads, byte[] pack) {
        GitRepository peer = new GitRepository() {
            @Override
            public Map<String, String> refs() {
                return heads;
            }

            @Override
            public void fetch(Fetch selection) throws IOException {
                selection.wants(heads);
                try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(pack))) {
                    selection.ingest(input);
                }
            }

            @Override
            public PushResult push(UpdateSelection selection, boolean atomic, PackSource source) {
                throw new AssertionError("unexpected push");
            }
        };
        return new SmartHttpGitRemoteGateway(peer, Credentials.none());
    }

    private record Entry(GitObjectType type, byte[] content) {
        private String id() {
            try (ObjectInserter.Formatter formatter = new ObjectInserter.Formatter()) {
                return formatter.idFor(type == GitObjectType.TREE ? Constants.OBJ_TREE : Constants.OBJ_COMMIT,
                        content).name();
            }
        }
    }
}
