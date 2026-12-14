package pro.deta.orion.event.type;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventDispatcherTest {
    @Test
    void rejectsEventsPublishedBeforeStart() {
        EventDispatcher dispatcher = new EventDispatcher(16, event -> {});

        assertThatThrownBy(() -> dispatcher.publish(1, new ApplicationShutdownRequestedEvent("test")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("event dispatcher is stopped");
    }

    @Test
    void publishesEventsAfterStart() throws Exception {
        CountDownLatch handled = new CountDownLatch(1);
        EventDispatcher dispatcher = new EventDispatcher(16, event -> handled.countDown());

        dispatcher.start();
        try {
            dispatcher.publish(1, new ApplicationShutdownRequestedEvent("test"));

            assertThat(handled.await(1, TimeUnit.SECONDS)).isTrue();
        } finally {
            dispatcher.stop();
        }
    }

    @Test
    void drainsConcurrentPublishersAndRejectsEventsAfterStop() throws Exception {
        List<String> handled = new CopyOnWriteArrayList<>();
        EventDispatcher dispatcher = new EventDispatcher(2, message ->
                handled.add(((ApplicationShutdownRequestedEvent) message).getSource()));
        dispatcher.start();
        try {
            try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
                List<Future<?>> publications = new ArrayList<>();
                for (int publisher = 0; publisher < 4; publisher++) {
                    String prefix = publisher + ":";
                    publications.add(executor.submit(() -> {
                        for (int number = 0; number < 64; number++) {
                            dispatcher.publish(1, new ApplicationShutdownRequestedEvent(prefix + number));
                        }
                    }));
                }
                for (Future<?> publication : publications) publication.get(5, TimeUnit.SECONDS);
            }
        } finally {
            dispatcher.stop();
        }
        assertThat(handled).hasSize(256).doesNotHaveDuplicates();
        assertThatThrownBy(() -> dispatcher.publish(1, new ApplicationShutdownRequestedEvent("after stop")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void waitsForQueueCapacityAndDrainsAcceptedEventsOnStop() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> handled = new CopyOnWriteArrayList<>();
        EventDispatcher dispatcher = new EventDispatcher(2, message -> {
            ApplicationShutdownRequestedEvent event = (ApplicationShutdownRequestedEvent) message;
            if (event.getSource().equals("0")) {
                entered.countDown();
                try {
                    release.await();
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
            }
            handled.add(event.getSource());
        });

        dispatcher.start();
        try {
            try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
                try {
                    dispatcher.publish(1, new ApplicationShutdownRequestedEvent("0"));
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    Future<?> publication = executor.submit(() -> {
                        for (int number = 1; number <= 8; number++) {
                            dispatcher.publish(1, new ApplicationShutdownRequestedEvent(Integer.toString(number)));
                        }
                    });

                    assertThatThrownBy(() -> publication.get(200, TimeUnit.MILLISECONDS))
                            .isInstanceOf(java.util.concurrent.TimeoutException.class);
                    release.countDown();
                    publication.get(5, TimeUnit.SECONDS);
                } finally {
                    release.countDown();
                }
            }
        } finally {
            dispatcher.stop();
        }

        assertThat(handled).containsExactly("0", "1", "2", "3", "4", "5", "6", "7", "8");
    }
}
