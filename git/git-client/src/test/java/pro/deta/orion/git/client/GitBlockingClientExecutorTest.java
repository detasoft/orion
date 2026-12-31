package pro.deta.orion.git.client;

import org.junit.jupiter.api.Test;
import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class GitBlockingClientExecutorTest {
    @Test
    void reportsOperationTimeoutWithoutWaitingForASlowClose() {
        CountDownLatch release = new CountDownLatch(1);
        GitClientTransportSession session = new GitClientTransportSession() {
            @Override
            public BufferedByteInputV2 input() { throw new UnsupportedOperationException(); }

            @Override
            public BufferedByteOutput output() { throw new UnsupportedOperationException(); }

            @Override
            public void close() {
                awaitUninterruptibly(release);
            }
        };
        Duration timeout = Duration.ofMillis(50);
        GitClientOptions options = new GitClientOptions(timeout, timeout, timeout, timeout,
                GitClientOptions.defaults().maximumPackBytes());
        try {
            GitClientResult<Void> result = assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                    GitBlockingClientExecutor.execute((service, uri, opened) -> session,
                            InitialRequestService.UPLOAD_PACK, URI.create("ssh://git@example.test/repo.git"), options,
                            opened -> {
                                awaitUninterruptibly(release);
                                return null;
                            }));

            assertThat(((GitClientResult.Failed<Void>) result).failure().kind())
                    .isEqualTo(GitClientFailure.Kind.TIMEOUT);
        } finally {
            release.countDown();
        }
    }

    /** Blocks like a stuck process or socket would, ignoring interrupts until the latch opens. */
    static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException error) {
                interrupted = true;
                if (latch.getCount() == 0) break;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
