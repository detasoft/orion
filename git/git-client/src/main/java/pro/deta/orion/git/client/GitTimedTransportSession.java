package pro.deta.orion.git.client;

import io.netty.buffer.ByteBuf;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class GitTimedTransportSession implements GitClientTransportSession {
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon(true)
                            .name("orion-git-timeout-", 0).factory());
    private static final Watchdog DEFAULT_WATCHDOG = (action, timeout) -> {
        ScheduledFuture<?> future = WATCHDOG.schedule(
                action, timeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
        return () -> future.cancel(false);
    };
    private final GitClientTransportSession delegate;
    private final BufferedByteInputV2 input;
    private final BufferedByteOutput output;
    private final Duration writeTimeout;
    private final Watchdog watchdog;
    private final AtomicBoolean closed = new AtomicBoolean();

    static GitClientTransportSession wrap(
            GitClientTransportSession delegate,
            GitClientOptions options) {
        return wrap(delegate, options, DEFAULT_WATCHDOG);
    }

    static GitClientTransportSession wrap(
            GitClientTransportSession delegate,
            GitClientOptions options,
            Watchdog watchdog) {
        return new GitTimedTransportSession(delegate, options, watchdog);
    }

    private GitTimedTransportSession(
            GitClientTransportSession delegate,
            GitClientOptions options,
            Watchdog watchdog) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(options, "options");
        writeTimeout = options.writeTimeout();
        this.watchdog = watchdog;
        input = new BufferedByteInputV2(new TimedInput(delegate.input(), options.readTimeout()));
        output = new TimedOutput(delegate.output());
    }

    @Override
    public BufferedByteInputV2 input() {
        return input;
    }

    @Override
    public BufferedByteOutput output() {
        return output;
    }

    @Override
    public void finishRequest() throws IOException {
        within(writeTimeout, () -> {
            delegate.finishRequest();
            return null;
        });
    }

    /** The watchdog, a cancelling caller and the owner may all close; only the first reaches the delegate. */
    @Override
    public void close() throws IOException {
        if (closed.compareAndSet(false, true)) {
            delegate.close();
        }
    }

    private <T> T within(Duration timeout, IoCall<T> call)
            throws IOException {
        return within(watchdog, timeout, this::closeAfterTimeout, call);
    }

    /** Runs one blocking I/O call; when it outlives the timeout, {@code abort} unblocks it and TIMEOUT is thrown. */
    static <T> T within(Duration timeout, Runnable abort, IoCall<T> call) throws IOException {
        return within(DEFAULT_WATCHDOG, timeout, abort, call);
    }

    private static <T> T within(Watchdog watchdog, Duration timeout, Runnable abort, IoCall<T> call)
            throws IOException {
        AtomicInteger state = new AtomicInteger();
        // The deadline is claimed on the timer thread, so a call returning after it can no longer succeed. Only the
        // abort moves to its own thread: closing may wait for a process or socket, and the single timer thread must
        // stay free for every other session's deadline.
        Cancellation cancellation = watchdog.schedule(() -> {
            if (state.compareAndSet(0, 2)) {
                Thread.ofVirtual().start(abort);
            }
        }, timeout);
        try {
            T value = call.call();
            if (!state.compareAndSet(0, 1)) {
                throw timeoutFailure();
            }
            return value;
        } catch (CancellationException error) {
            // Aborting a pending future cancels it; that is the timeout, not a separate failure.
            if (state.get() == 2) throw timeoutFailure(error);
            throw error;
        } catch (IOException error) {
            if (state.get() == 2) {
                throw timeoutFailure(error);
            }
            if (error instanceof SocketTimeoutException) {
                throw timeoutFailure(error);
            }
            state.compareAndSet(0, 1);
            if (state.get() == 2) {
                throw timeoutFailure(error);
            }
            throw error;
        } finally {
            cancellation.cancel();
        }
    }

    private void closeAfterTimeout() {
        try {
            close();
        } catch (IOException ignored) {
            // The timed-out I/O has the primary outcome.
        }
    }

    private static GitClientTransportException timeoutFailure() {
        return timeoutFailure(null);
    }

    private static GitClientTransportException timeoutFailure(Throwable cause) {
        return new GitClientTransportException(
                GitClientFailure.Kind.TIMEOUT,
                true,
                "Git transport I/O timed out",
                cause);
    }

    @FunctionalInterface
    interface IoCall<T> {
        T call() throws IOException;
    }

    @FunctionalInterface
    interface Watchdog {
        Cancellation schedule(Runnable action, Duration timeout);
    }

    @FunctionalInterface
    interface Cancellation {
        void cancel();
    }

    private final class TimedInput implements BufferedByteInputV2.Source {
        private final BufferedByteInputV2 delegate;
        private final Duration timeout;
        private TimedInput(
                BufferedByteInputV2 delegate,
                Duration timeout) {
            this.delegate = delegate;
            this.timeout = timeout;
        }

        @Override
        public ByteBuffer read() throws IOException {
            return within(timeout, delegate::buffer);
        }

        @Override
        public void release() {}

        @Override
        public void close() {}
    }

    private final class TimedOutput implements BufferedByteOutput {
        private final BufferedByteOutput delegate;

        private TimedOutput(BufferedByteOutput delegate) {
            this.delegate = delegate;
        }

        @Override
        public void write(ByteBuf buffer) throws IOException {
            within(writeTimeout, () -> {
                delegate.write(buffer);
                return null;
            });
        }

        @Override
        public void flush() throws IOException {
            within(writeTimeout, () -> {
                delegate.flush();
                return null;
            });
        }
    }
}
