package pro.deta.orion.git.parser.v2;

import org.junit.jupiter.api.Test;
import pro.deta.orion.git.parser.v2.GitRepository.PushResult;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class PushResultPreflightTest {
    private static final RefId MAIN = new RefId("refs/heads/main");
    private static final ObjectId FIRST = new ObjectId("1".repeat(40));
    private static final ObjectId SECOND = new ObjectId("2".repeat(40));
    private static final Map<String, String> ADVERTISED = Map.of(MAIN.value(), FIRST.toHex());

    @Test
    void answersWithoutSendingOnlyForANoOpOrAStaleExpectation() {
        assertThat(status(new RefUpdate(MAIN, Optional.of(FIRST), Optional.of(FIRST))))
                .contains(RefUpdateResult.Status.APPLIED);
        assertThat(status(new RefUpdate(MAIN, Optional.of(SECOND), Optional.of(FIRST))))
                .contains(RefUpdateResult.Status.EXPECTED_OLD_MISMATCH);
        assertThat(status(new RefUpdate(MAIN, Optional.of(FIRST), Optional.of(SECOND)))).isEmpty();
        RefUpdate other = new RefUpdate(new RefId("refs/heads/other"), Optional.empty(), Optional.of(FIRST));
        assertThat(PushResult.preflight(ADVERTISED,
                List.of(new RefUpdate(MAIN, Optional.of(FIRST), Optional.of(FIRST)), other))).isEmpty();
    }

    private static Optional<RefUpdateResult.Status> status(RefUpdate update) {
        return PushResult.preflight(ADVERTISED, List.of(update)).map(result -> result.refs().getFirst().status());
    }
}
