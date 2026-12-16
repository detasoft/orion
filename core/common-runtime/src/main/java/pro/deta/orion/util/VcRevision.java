package pro.deta.orion.util;

import java.util.Objects;
import java.util.Optional;

public sealed interface VcRevision permits VcRevision.Stored, VcRevision.Absent {
    sealed interface ReadTarget permits Latest, Stored, Absent {}

    record Latest() implements ReadTarget {}

    record Ref(String value) {
        public Ref {
            Objects.requireNonNull(value, "value");
            if (value.isBlank()) throw new IllegalArgumentException("Ref must not be blank");
        }
    }

    record Absent() implements VcRevision, ReadTarget {}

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


