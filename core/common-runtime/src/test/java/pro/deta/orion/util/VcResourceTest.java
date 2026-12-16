package pro.deta.orion.util;

import org.junit.jupiter.api.Test;
import pro.deta.orion.event.OrionEventManager;

import java.io.IOException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VcResourceTest {
    @Test
    void storedIdentityIsIndependentOfTheRef() {
        VcRevision.Stored detached = new VcRevision.Stored("abc");
        VcRevision.Stored main = new VcRevision.Stored("abc", Optional.of(new VcRevision.Ref("main")));
        VcRevision.Stored topic = new VcRevision.Stored("abc", Optional.of(new VcRevision.Ref("topic")));

        assertThat(detached.ref()).isEmpty();
        assertThat(main).isEqualTo(detached).isEqualTo(topic).hasSameHashCodeAs(detached);
        assertThat(main).isNotEqualTo(new VcRevision.Stored("def", main.ref()));
    }

    @Test
    void readReturnsTheInferredResultAndClosesTheOperation() {
        TestResource resource = new TestResource();
        VcRevision.Stored revision = new VcRevision.Stored("stored");

        Boolean matches = resource.read(revision, operation -> operation.revision().equals(revision));

        assertThat(matches).isTrue();
        assertThat(resource.closes).isEqualTo(1);
    }

    @Test
    void readPreservesCheckedFailuresAndClosesTheOperation() {
        TestResource resource = new TestResource();
        IOException failure = new IOException("read failed");

        assertThatThrownBy(() -> resource.read(new VcRevision.Stored("stored"), operation -> {
            throw failure;
        })).isSameAs(failure);

        assertThat(resource.closes).isEqualTo(1);
    }

    @Test
    void cleanupFailureDoesNotReplaceTheReadFailure() {
        TestResource resource = new TestResource();
        IOException failure = new IOException("read failed");
        resource.closeFailure = new IllegalStateException("close failed");

        assertThatThrownBy(() -> resource.read(new VcRevision.Stored("stored"), operation -> {
            throw failure;
        })).isSameAs(failure);

        assertThat(failure.getSuppressed()).containsExactly(resource.closeFailure);
        assertThat(resource.closes).isEqualTo(1);
    }

    @Test
    void propagatesCheckedFailureAfterCommit() {
        TestResource resource = new TestResource();
        IOException failure = new IOException("publication failed");
        try (TestResource.Access operation = resource.new Access(new VcRevision.Stored("base")) {
            @Override
            protected VcRevision.Stored commitChanges(VcChangeDescription description) {
                return new VcRevision.Stored("saved");
            }

            @Override
            protected void afterCommit(VcRevision.Stored committed) throws IOException {
                throw failure;
            }
        }) {
            assertThatThrownBy(() -> operation.commit(VcChangeDescription.EMPTY)).isSameAs(failure);
        }
    }

    private static final class TestResource extends VcResource<TestResource.Access> {
        private int closes;
        private RuntimeException closeFailure;

        private TestResource() {
            super(new OrionEventManager());
        }

        @Override
        protected Access createOperation(VcRevision.ReadTarget revision) {
            return new Access((VcRevision.Stored) revision);
        }

        private class Access extends VcOperation {
            private Access(VcRevision.Stored revision) {
                super(revision);
            }

            @Override
            protected VcRevision.Stored commitChanges(VcChangeDescription description) {
                throw new AssertionError("Read must not commit");
            }

            @Override
            public void close() {
                closes++;
                if (closeFailure != null) throw closeFailure;
            }
        }
    }
}
