package pro.deta.orion.event;

import org.junit.jupiter.api.Test;
import pro.deta.orion.util.Subscription;
import pro.deta.orion.event.type.ApplicationShutdownRequestedEvent;
import pro.deta.orion.event.type.OrionEvent;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OrionEventManagerTest {
    @Test
    void holdsAllPublicationKeysUntilFailureAndLeavesOtherStripesFree() throws Exception {
        OrionEventManager events = new OrionEventManager();
        List<String> received = new CopyOnWriteArrayList<>();
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> received.add(event.getSource()));
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        events.onStart();
        try (ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> first = writers.submit(() -> assertThatThrownBy(() ->
                    events.execute(List.of(1, 63, 65), () -> {
                        started.countDown();
                        await(release);
                        events.publish(63, new ApplicationShutdownRequestedEvent("first"));
                        throw new IllegalStateException("failed after publication");
                    })).hasMessage("failed after publication"));
            Future<?> second;
            Future<?> third;
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                second = writers.submit(() -> events.execute(List.of(2, 63), () -> {
                    events.publish(63, new ApplicationShutdownRequestedEvent("second"));
                    return null;
                }));
                third = writers.submit(() -> events.publish(1, new ApplicationShutdownRequestedEvent("third")));
                assertThatThrownBy(() -> second.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                assertThatThrownBy(() -> third.get(100, TimeUnit.MILLISECONDS))
                        .isInstanceOf(TimeoutException.class);
                events.publishAndWait(2, new ApplicationShutdownRequestedEvent("independent"));
                assertThat(received).containsExactly("independent");
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            third.get(5, TimeUnit.SECONDS);
            events.awaitIdle();
            assertThat(received).containsSubsequence("first", "second").contains("third");
        } finally {
            events.onStop();
        }
    }

    @Test
    void releasesPublicationKeyBeforeHandlerCompletes() throws Exception {
        OrionEventManager events = new OrionEventManager();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> {
            entered.countDown();
            await(release);
        });
        events.onStart();
        try (ExecutorService writers = Executors.newSingleThreadExecutor()) {
            try {
                events.execute(List.of(1), () -> {
                    assertThatThrownBy(events::awaitIdle)
                            .hasMessage("Cannot wait for delivery while publishing");
                    events.publish(1, new ApplicationShutdownRequestedEvent("first"));
                    return null;
                });
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(writers.submit(() -> events.execute(List.of(1), () -> "second"))
                        .get(5, TimeUnit.SECONDS)).isEqualTo("second");
            } finally {
                release.countDown();
            }
        } finally {
            events.onStop();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("Publication stalled");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void dispatchesIndependentSubscriptionsInRegistrationOrder() {
        OrionEventManager events = new OrionEventManager();
        List<Integer> received = new CopyOnWriteArrayList<>();
        java.util.function.Consumer<ApplicationShutdownRequestedEvent> listener = event -> received.add(3);
        Subscription first = events.subscribe(ApplicationShutdownRequestedEvent.class, listener);
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> received.add(1));
        events.subscribe(ApplicationShutdownRequestedEvent.class, listener);
        events.onStart();
        try {
            events.publishAndWait(1, new ApplicationShutdownRequestedEvent("first"));
            assertThat(received).containsExactly(3, 1, 3);
            received.clear();
            first.close();
            first.close();
            events.publishAndWait(1, new ApplicationShutdownRequestedEvent("second"));
            assertThat(received).containsExactly(1, 3);
        } finally {
            events.onStop();
        }
    }

    @Test
    void dispatchesNestedEventsInOrderDespiteAnotherHandlerFailure() throws Exception {
        OrionEventManager events = new OrionEventManager();
        ApplicationShutdownRequestedEvent nested = new ApplicationShutdownRequestedEvent("nested");
        Thread publisher = Thread.currentThread();
        List<String> received = new CopyOnWriteArrayList<>();
        List<Thread> handlerThreads = new CopyOnWriteArrayList<>();
        CountDownLatch handled = new CountDownLatch(2);
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> {
            throw new IllegalStateException("failed subscriber");
        });
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> {
            if (event.getSource().equals("parent")) event.publish(nested);
        });
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> {
            received.add(event.getSource());
            handlerThreads.add(Thread.currentThread());
            handled.countDown();
        });

        events.onStart();
        try {
            events.publish(1, new ApplicationShutdownRequestedEvent("parent"));
            assertThat(handled.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            events.onStop();
        }

        assertThat(received).containsExactly("parent", "nested");
        assertThat(handlerThreads).hasSize(2).doesNotContain(publisher);
        assertThat(handlerThreads.get(0)).isSameAs(handlerThreads.get(1));
        assertThatThrownBy(() -> nested.publish(nested)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void drainsTheWholeCascadeBeforeAnotherRootWithTheSameKey() throws Exception {
        OrionEventManager events = new OrionEventManager();
        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ApplicationShutdownRequestedEvent child = new ApplicationShutdownRequestedEvent("child");
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> {
            received.add(event.getSource());
            if (event == child) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                event.publish(new ApplicationShutdownRequestedEvent("grandchild"));
                throw new IllegalStateException("failed after publication");
            }
            if (event.getSource().equals("A")) event.publish(child);
        });
        OrionEvent otherType = new OrionEvent() {};
        events.subscribe(otherType.getClass(), event -> received.add("B"));
        events.subscribe(ApplicationShutdownRequestedEvent.class, event -> {
            if (event.getSource().equals("A")) received.add("last subscriber");
        });
        events.onStart();
        try {
            events.publish(1, new ApplicationShutdownRequestedEvent("A"));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> child.publish(child)).isInstanceOf(IllegalStateException.class);
            events.publish(1, otherType);
            events.publish(1, new ApplicationShutdownRequestedEvent("C"));
            events.publishAndWait(2, new ApplicationShutdownRequestedEvent("independent"));
            assertThat(received).containsExactly("A", "last subscriber", "child", "independent");
        } finally {
            release.countDown();
            events.onStop();
        }
        assertThat(received).endsWith("grandchild", "B", "C");
    }

    @Test
    void closedSubscriptionDoesNotReceiveLaterEvents() {
        OrionEventManager events = new OrionEventManager();
        AtomicInteger received = new AtomicInteger();
        Subscription subscription = events.subscribe(ApplicationShutdownRequestedEvent.class,
                event -> received.incrementAndGet());

        events.onStart();
        try {
            events.publishAndWait(1, new ApplicationShutdownRequestedEvent("before close"));
            subscription.close();
            events.publishAndWait(1, new ApplicationShutdownRequestedEvent("after close"));
        } finally {
            subscription.close();
            events.onStop();
        }

        assertThat(received).hasValue(1);
    }
}
