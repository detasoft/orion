package pro.deta.orion.event.type;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Each stripe runs one root and its entire FIFO cascade before starting the next root.
 * Execute reserves all requested stripes together for a synchronous change and its publications.
 * The caller runs the operation outside the monitor. Delivery never acquires the reservation.
 * Root queues are unbounded. A barrier snapshots the last accepted task on every stripe.
 */
public final class EventDispatcher {
    private final Stripe[] stripes = new Stripe[PublicationLock.STRIPES];
    private final PublicationLock publicationLock = new PublicationLock();
    private final Consumer<OrionEvent> handler;
    private volatile boolean running;

    public EventDispatcher(Consumer<OrionEvent> handler) {
        this.handler = Objects.requireNonNull(handler);
        for (int i = 0; i < stripes.length; i++) stripes[i] = new Stripe(i);
    }

    public void start() {
        synchronized (publicationLock) {
            if (stripes[0].executor.isShutdown()) throw new IllegalStateException("Event dispatcher is stopped");
            running = true;
        }
    }

    public boolean isRunning() {
        return running;
    }

    public <T> T execute(Collection<?> keys, Supplier<T> operation) {
        return publicationLock.execute(keys, operation);
    }

    public void publish(Object key, OrionEvent event) {
        enqueue(key, event);
    }

    public CompletableFuture<Void> submit(Object key, OrionEvent event) {
        requireExternalThread();
        return enqueue(key, event).copy();
    }

    private CompletableFuture<Void> enqueue(Object key, OrionEvent event) {
        Objects.requireNonNull(event, "event");
        return publicationLock.publish(key, index -> {
            Stripe stripe = stripes[index];
            if (!running) throw new IllegalStateException("Orion event dispatcher is stopped");
            stripe.tail = CompletableFuture.runAsync(() -> stripe.drain(event, handler), stripe.executor);
            return stripe.tail;
        });
    }

    public CompletableFuture<Void> barrier() {
        requireExternalThread();
        synchronized (publicationLock) {
            CompletableFuture<?>[] tails = new CompletableFuture<?>[stripes.length];
            for (int i = 0; i < stripes.length; i++) tails[i] = stripes[i].tail;
            return CompletableFuture.allOf(tails);
        }
    }

    private void requireExternalThread() {
        if (publicationLock.isPublisher()) {
            throw new IllegalStateException("Cannot wait for delivery while publishing");
        }
        for (Stripe stripe : stripes) {
            if (Thread.currentThread() == stripe.worker) {
                throw new IllegalStateException("Cannot wait on an event dispatcher thread");
            }
        }
    }

    public void stop() {
        requireExternalThread();
        synchronized (publicationLock) {
            running = false;
            for (Stripe stripe : stripes) stripe.executor.shutdown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            for (Stripe stripe : stripes) {
                if (!stripe.executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    throw new IllegalStateException("Timed out draining events");
                }
            }
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted draining events", failure);
        }
    }

    static final class Stripe {
        final ArrayDeque<OrionEvent> pending = new ArrayDeque<>();
        volatile Thread worker;
        private final ExecutorService executor;
        private CompletableFuture<Void> tail = CompletableFuture.completedFuture(null);

        Stripe(int index) {
            executor = Executors.newSingleThreadExecutor(task ->
                    worker = Thread.ofVirtual().name("orion-events-" + index).unstarted(task));
        }

        private void drain(OrionEvent root, Consumer<OrionEvent> handler) {
            pending.addLast(root);
            try {
                while (!pending.isEmpty()) pending.removeFirst().dispatch(this, handler);
            } finally {
                pending.clear();
            }
        }
    }
}
