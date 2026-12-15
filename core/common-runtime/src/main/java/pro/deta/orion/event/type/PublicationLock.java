package pro.deta.orion.event.type;

import java.util.Collection;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Reserves all stripes for a change together. Only the owner can enqueue on a reserved stripe.
 * Changes run outside the monitor. Enqueueing holds it only until the task has been submitted.
 */
final class PublicationLock {
    static final int STRIPES = Long.SIZE;
    private final Thread[] publishers = new Thread[STRIPES];
    private long occupied;

    private static int stripeIndex(Object key) {
        int hash = key.hashCode();
        return (hash ^ (hash >>> 16)) & (STRIPES - 1);
    }

    <T> T execute(Collection<?> keys, Supplier<T> operation) {
        long mask = 0;
        for (Object key : keys) mask |= 1L << stripeIndex(key);
        if (mask == 0) return operation.get();
        synchronized (this) {
            awaitAvailable(mask);
            occupied |= mask;
            setPublisher(mask, Thread.currentThread());
        }
        try {
            return operation.get();
        } finally {
            synchronized (this) {
                setPublisher(mask, null);
                occupied &= ~mask;
                notifyAll();
            }
        }
    }

    private void setPublisher(long mask, Thread publisher) {
        while (mask != 0) {
            publishers[Long.numberOfTrailingZeros(mask)] = publisher;
            mask &= mask - 1;
        }
    }

    private void awaitAvailable(long mask) {
        while ((occupied & mask) != 0) {
            if (isPublisher()) {
                throw new IllegalStateException("Cannot wait for another stripe while publishing");
            }
            try {
                wait();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting to publish", failure);
            }
        }
    }

    <T> T publish(Object key, IntFunction<T> enqueue) {
        int index = stripeIndex(key);
        synchronized (this) {
            if (publishers[index] != Thread.currentThread()) awaitAvailable(1L << index);
            return enqueue.apply(index);
        }
    }

    synchronized boolean isPublisher() {
        for (Thread publisher : publishers) {
            if (publisher == Thread.currentThread()) return true;
        }
        return false;
    }
}
