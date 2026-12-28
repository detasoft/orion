package pro.deta.orion.git.parser.v2;

import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** A local, proxied or remote peer in a Git exchange. Streams are borrowed for one call only. */
public interface GitRepository {
    Map<String, String> refs() throws IOException;

    /** Select wants from this exchange's advertisement. Only publish ingested objects after success. */
    void fetch(Fetch selection) throws IOException;

    PushResult push(UpdateSelection selection, boolean atomic, PackSource source) throws IOException;

    default PushResult push(List<RefUpdate> updates, boolean atomic, PackSource source) throws IOException {
        return push(ignored -> updates, atomic, source);
    }

    @FunctionalInterface
    interface UpdateSelection {
        List<RefUpdate> select(Map<String, String> advertised) throws IOException;
    }

    interface Fetch {
        List<ObjectId> wants(Map<String, String> refs) throws IOException;
        List<ObjectId> haves();
        void ingest(BufferedByteInputV2 input) throws IOException;
    }

    @FunctionalInterface
    interface PackSource {
        void write(BufferedByteOutput out) throws IOException;
    }

    record PushResult(Map<String, String> advertised, String unpackStatus, List<RefUpdateResult> refs) {
        public static Optional<PushResult> preflight(Map<String, String> advertised, List<RefUpdate> updates) {
            if (updates.size() != 1) return Optional.empty();
            RefUpdate update = updates.getFirst();
            Optional<ObjectId> observed = Optional.ofNullable(advertised.get(update.ref().value())).map(ObjectId::new);
            boolean matches = observed.equals(update.expectedOld());
            if (matches && !observed.equals(update.newId())) return Optional.empty();
            RefUpdateResult.Status status = matches ? RefUpdateResult.Status.APPLIED
                    : RefUpdateResult.Status.EXPECTED_OLD_MISMATCH;
            return Optional.of(new PushResult(advertised, "ok",
                    List.of(new RefUpdateResult(update, status, Optional.empty()))));
        }

        public PushResult {
            advertised = Map.copyOf(advertised);
            refs = List.copyOf(refs);
        }
    }
}
