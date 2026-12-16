package pro.deta.orion.util;

import java.util.Objects;
import java.util.Optional;

public sealed interface VcRevision permits VcRevision.Stored, VcRevision.Absent {
    Optional<Ref> ref();

    sealed interface ReadTarget permits Latest, Stored, Absent {}

    record Latest() implements ReadTarget {}

    record Ref(String value) {
        public Ref {
            Objects.requireNonNull(value, "value");
            if (value.isBlank()) throw new IllegalArgumentException("Ref must not be blank");
        }
    }

    /** A ref identifies the intended creation target without changing the identity of an absent revision. */
    record Absent(Optional<Ref> ref) implements VcRevision, ReadTarget {
        public Absent() {
            this(Optional.empty());
        }

        public Absent {
            Objects.requireNonNull(ref, "ref");
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Absent;
        }

        @Override
        public int hashCode() {
            return 0;
        }
    }

    /** The ref records how the revision was opened. Only the stored value identifies the revision. */
    record Stored(String value, Optional<Ref> ref) implements VcRevision, ReadTarget {
        public Stored(String value) {
            this(value, Optional.empty());
        }

        public Stored {
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(ref, "ref");
            if (value.isBlank()) {
                throw new IllegalArgumentException("Revision must not be blank");
            }
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Stored stored && value.equals(stored.value);
        }

        @Override
        public int hashCode() {
            return value.hashCode();
        }
    }
}


