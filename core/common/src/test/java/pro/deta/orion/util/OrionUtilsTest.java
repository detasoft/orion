package pro.deta.orion.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class OrionUtilsTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void preservesInterruptionWhenWaitingForCompletion(int seconds) {
        CompletableFuture<String> future = new CompletableFuture<>();
        try {
            Thread.currentThread().interrupt();

            Result<String> result = OrionUtils.waitForCompletion(future, seconds);

            assertThat(result).isEqualTo(new Result.Failure<String>(Result.FailureCode.GENERAL));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(future).isNotDone();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void returnsCompletedValue() {
        Result<String> result = OrionUtils.waitForCompletion(CompletableFuture.completedFuture("done"));

        assertThat(result).isEqualTo(new Result.Success<>("done"));
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }

    @Test
    void reportsExecutionFailureWithoutSettingInterruptFlag() {
        CompletableFuture<String> future = CompletableFuture.failedFuture(new IllegalStateException("failed"));

        assertThat(OrionUtils.waitForCompletion(future))
                .isEqualTo(new Result.Failure<String>(Result.FailureCode.GENERAL));
        assertThat(Thread.currentThread().isInterrupted()).isFalse();
    }
}
