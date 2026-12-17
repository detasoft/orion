package pro.deta.orion.git.nativestorage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import pro.deta.orion.git.fileapi.GitEntry;
import pro.deta.orion.git.fileapi.GitFileAccess;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.GitRefConflictException;
import pro.deta.orion.test.util.OrionTestRuntime;
import pro.deta.orion.util.VcChangeDescription;
import pro.deta.orion.util.VcRevision;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitRefTest {
    @RegisterExtension
    final OrionTestRuntime runtime = new OrionTestRuntime();

    private NativeGitRepository repository() {
        NativeGitRepositoryProvider provider = NativeGitRepositoryProvider.inMemory(runtime.events());
        runtime.own(provider);
        return provider.create("demo").valueOrFailure("repository");
    }

    @Test
    void pinsAbsentAndStoredExpectationsToOneRef() throws Exception {
        NativeGitRepository repository = repository();
        GitRef main = repository.ref("main");
        GitRef other = repository.ref("develop");
        assertThat(main.id().value()).isEqualTo("refs/heads/main");
        assertThat(repository.ref("refs/heads/main").id()).isEqualTo(main.id());
        assertThatThrownBy(() -> repository.ref(null)).isInstanceOf(NullPointerException.class)
                .hasMessage("name");
        assertThatThrownBy(main::open).isInstanceOf(FileNotFoundException.class);
        VcRevision.Stored first;
        try (GitFileAccess files = main.openOrCreate()) {
            assertThat(files.revision()).isInstanceOf(VcRevision.Absent.class);
            assertThat(files.revision().ref()).contains(main.id());
            files.entry("file").write(new byte[]{1});
            first = files.commit(VcChangeDescription.EMPTY);
            assertThatThrownBy(() -> other.update(files.revision(), first))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(main.head()).isEmpty();
        assertThat(other.head()).isEmpty();
        try (GitFileAccess files = main.openOrCreate()) {
            files.entry("file").write(new byte[]{2});
            VcRevision.Stored loser = files.commit(VcChangeDescription.EMPTY);
            main.createAt(first);
            assertThatThrownBy(() -> main.update(files.revision(), loser))
                    .isInstanceOf(GitRefConflictException.class);
            assertThatThrownBy(() -> main.createAt(loser)).isInstanceOf(GitRefConflictException.class);
            other.createAt(first);
            assertThatThrownBy(() -> main.update(other.head().orElseThrow(), loser))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(main.head()).contains(first);
            assertThat(other.head()).contains(first);
        }
    }

    @Test
    void opensOnlyDirectCommitsAndAlwaysClosesReadOperations() throws Exception {
        NativeGitRepository repository = repository();
        GitRef light = repository.ref("refs/tags/light");
        try (GitFileAccess files = light.openOrCreate()) {
            light.createAt(files.commit(VcChangeDescription.EMPTY));
        }
        VcRevision.Stored commit = light.head().orElseThrow();
        assertThat(commit.ref()).contains(new VcRevision.Ref("refs/tags/light"));
        assertThatThrownBy(() -> light.read(files -> {
            assertThat(files.revision()).isEqualTo(commit);
            throw new IOException("callback");
        })).isInstanceOf(IOException.class).hasMessage("callback");
        assertThat(repository.index().activeAccesses()).isEmpty();
        ObjectId tag = repository.writeObject(GitObjectType.TAG, ("object " + commit.value()
                + "\ntype commit\ntag v1\ntagger A <a@test> 1 +0000\n\nrelease\n").getBytes(StandardCharsets.US_ASCII));
        for (GitObjectType type : List.of(GitObjectType.TAG, GitObjectType.TREE, GitObjectType.BLOB)) {
            ObjectId target = type == GitObjectType.TAG ? tag : repository.writeObject(type, new byte[0]);
            GitRef ref = repository.ref("refs/tags/" + type);
            ref.createAt(new VcRevision.Stored(target.toHex()));
            assertThat(ref.head().orElseThrow().value()).isEqualTo(target.toHex());
            assertThatThrownBy(ref::open).cause().isInstanceOf(GitOperationException.class)
                    .hasMessageContaining(ref.id().value()).hasMessageContaining(type.name());
            assertThatThrownBy(ref::openOrCreate).cause().isInstanceOf(GitOperationException.class)
                    .hasMessageContaining(ref.id().value()).hasMessageContaining(type.name());
        }
        GitRef broken = repository.ref("broken");
        RefUpdate missing = new RefUpdate(new RefId(broken.id().value()), Optional.empty(),
                Optional.of(new ObjectId("1".repeat(40))));
        repository.index().withAccess(List.of(missing), access -> {
            access.apply();
            return null;
        });
        assertThatThrownBy(broken::openOrCreate).cause().isInstanceOf(GitOperationException.class)
                .hasMessageContaining("Object not found");
    }

    @Test
    void missingCommitDoesNotFallBackToTheSelectedRepositoryHead() throws Exception {
        NativeGitRepository source = repository();
        VcRevision.Stored foreign;
        try (GitFileAccess files = source.ref("main").openOrCreate()) {
            files.entry("foreign").write(new byte[]{1});
            foreign = files.commit(VcChangeDescription.EMPTY);
        }
        NativeGitRepository selected = repository();
        GitRef main = selected.ref("main");
        try (GitFileAccess files = main.openOrCreate()) {
            files.entry("local").write(new byte[]{2});
            main.update(files.revision(), files.commit(VcChangeDescription.EMPTY));
        }
        try (GitFileAccess latest = selected.openFiles(new VcRevision.Latest())) {
            assertThat(latest.revision().ref()).isEmpty();
            assertThat(latest.entry("local").readBytes()).containsExactly(2);
        }
        assertThatThrownBy(() -> selected.openFiles(foreign))
                .cause().isInstanceOf(GitOperationException.class)
                .hasMessageContaining("Object not found").hasMessageContaining(foreign.value());
        assertThat(selected.index().activeAccesses()).isEmpty();
    }

    @Test
    void opensUnpublishedCommitAfterItsSourceBranchMoves() throws Exception {
        NativeGitRepository repository = repository();
        GitRef main = repository.ref("main");
        try (GitFileAccess files = main.openOrCreate()) {
            files.entry("file").write(new byte[]{1});
            main.update(files.revision(), files.commit(VcChangeDescription.EMPTY));
        }
        VcRevision expected;
        VcRevision.Stored middle;
        try (GitFileAccess files = main.open()) {
            expected = files.revision();
            files.entry("file").write(new byte[]{2});
            middle = files.commit(VcChangeDescription.EMPTY);
        }
        VcRevision.Stored winner;
        try (GitFileAccess files = main.open()) {
            files.entry("file").write(new byte[]{4});
            winner = files.commit(VcChangeDescription.EMPTY);
            main.update(files.revision(), winner);
        }
        VcRevision.Stored tip;
        try (GitFileAccess next = repository.openFiles(middle)) {
            assertThat(next.entry("file").readBytes()).containsExactly(2);
            next.entry("file").write(new byte[]{3});
            tip = next.commit(VcChangeDescription.EMPTY);
        }
        String commit = new String(repository.readObject(new ObjectId(tip.value())).orElseThrow().data(),
                StandardCharsets.UTF_8);
        assertThat(commit).contains("\nparent " + middle.value() + "\n");
        assertThatThrownBy(() -> main.update(expected, tip)).isInstanceOf(GitRefConflictException.class);
        assertThat(main.head()).contains(winner);
        byte[] before = repository.readFiles(middle, files -> files.entry("file").readBytes());
        byte[] after = repository.readFiles(tip, files -> files.entry("file").readBytes());
        assertThat(before).containsExactly(2);
        assertThat(after).containsExactly(3);
    }

    @Test
    void publishesOnlyTheFinalCommitOfTwoOperations() throws Exception {
        NativeGitRepository repository = repository();
        GitRef main = repository.ref("main");
        VcRevision.Stored initial;
        try (GitFileAccess files = main.openOrCreate()) {
            files.entry("docs/api/README.md").write(new byte[]{1});
            initial = files.commit(VcChangeDescription.EMPTY);
            main.update(files.revision(), initial);
        }
        runtime.awaitEvents();
        List<RepositoryRefChanged> events = new CopyOnWriteArrayList<>();
        runtime.own(runtime.events().subscribe(RepositoryRefChanged.class, events::add));
        VcRevision.Stored tip;
        try (GitFileAccess files = main.open()) {
            GitEntry api = files.entry("docs/api");
            GitEntry readme = api.child("README.md");
            readme.write(new byte[]{readme.readBytes()[0], 2});
            api.child("example.md").write(new byte[]{3});
            for (GitEntry entry : api.list()) {
                assertThat(entry.isFile()).isTrue();
                assertThat(entry.readBytes()).isNotEmpty();
            }
            VcRevision.Stored middle = files.commit(VcChangeDescription.EMPTY);
            try (GitFileAccess next = repository.openFiles(middle)) {
                assertThat(next.entry(readme.path()).readBytes()).containsExactly(1, 2);
                next.entry("more").write(new byte[]{4});
                tip = next.commit(VcChangeDescription.EMPTY);
            }
            assertThat(main.head()).contains(initial);
            main.update(files.revision(), tip);
        }
        runtime.awaitEvents();
        assertThat(main.head()).contains(tip);
        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.previousCommit().orElseThrow().toHex()).isEqualTo(initial.value());
            assertThat(event.commit().toHex()).isEqualTo(tip.value());
        });
    }
}
