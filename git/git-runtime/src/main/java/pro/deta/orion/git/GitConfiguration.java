package pro.deta.orion.git;

import lombok.extern.slf4j.Slf4j;
import pro.deta.orion.util.Subscription;

import java.util.concurrent.Executor;
import java.util.function.Function;

/**
 * Registers repositories and activates proxies before network startup. On later revisions, registers
 * repositories synchronously and submits proxy activation to the executor.
 */
@Slf4j
public final class GitConfiguration implements AutoCloseable {
    private final Function<Runnable, Subscription> subscribe;
    private final Executor executor;
    private final Runnable registerRepositories;
    private final Runnable activateProxies;
    private Subscription subscription;

    public GitConfiguration(Function<Runnable, Subscription> subscribe, Executor executor,
            Runnable registerRepositories, Runnable activateProxies) {
        this.subscribe = subscribe;
        this.executor = executor;
        this.registerRepositories = registerRepositories;
        this.activateProxies = activateProxies;
    }

    public synchronized void start() {
        if (subscription != null) throw new IllegalStateException("Git configuration already started");
        subscription = subscribe.apply(() -> {
            registerRepositories.run();
            executor.execute(this::reload);
        });
        try {
            registerRepositories.run();
            activateProxies.run();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private synchronized void reload() {
        if (subscription == null) return;
        try {
            activateProxies.run();
        } catch (RuntimeException failure) {
            log.error("Cannot apply Git configuration", failure);
        }
    }

    public synchronized boolean isRunning() {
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
