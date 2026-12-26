package pro.deta.orion.component;

import lombok.extern.slf4j.Slf4j;
import pro.deta.orion.util.Subscription;

import java.util.concurrent.Executor;
import java.util.function.Function;

/** Applies the first revision before network startup and later revisions off the editor's event thread. */
@Slf4j
final class GitConfiguration implements AutoCloseable {
    private final Function<Runnable, Subscription> subscribe;
    private final Executor executor;
    private final Runnable applyCurrent;
    private Subscription subscription;

    GitConfiguration(Function<Runnable, Subscription> subscribe, Executor executor, Runnable applyCurrent) {
        this.subscribe = subscribe;
        this.executor = executor;
        this.applyCurrent = applyCurrent;
    }

    synchronized void start() {
        if (subscription != null) throw new IllegalStateException("Git configuration already started");
        subscription = subscribe.apply(() -> executor.execute(this::reload));
        try {
            applyCurrent.run();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private synchronized void reload() {
        if (subscription == null) return;
        try {
            applyCurrent.run();
        } catch (RuntimeException failure) {
            log.error("Cannot apply Git configuration", failure);
        }
    }

    synchronized boolean isRunning() {
        return subscription != null;
    }

    @Override
    public synchronized void close() {
        if (subscription != null) {
            subscription.close();
            subscription = null;
        }
    }
}
