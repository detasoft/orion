package pro.deta.orion.event;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import pro.deta.orion.util.EventListeners;
import pro.deta.orion.util.Subscription;
import pro.deta.orion.event.type.EventDispatcher;
import pro.deta.orion.event.type.OrionEvent;
import pro.deta.orion.lifecycle.state.ServiceLifecycleStateMachineAdapter;

import java.util.Collection;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Routes events by concrete type in registration order. Equal publication keys serialize
 * entire cascades across event types. Handlers on different stripes may run concurrently.
 */
@Singleton
public class OrionEventManager implements ServiceLifecycleStateMachineAdapter.ServiceLifecycle {
    private final EventDispatcher dispatcher = new EventDispatcher(this::dispatch);
    private final ConcurrentHashMap<Class<? extends OrionEvent>, EventListeners<OrionEvent>> registrations =
            new ConcurrentHashMap<>();

    @Inject
    public OrionEventManager() {}

    @Override
    public void onStart() {
        dispatcher.start();
    }

    @Override
    public void onStop() {
        dispatcher.stop();
    }

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public boolean isRunning() {
        return dispatcher.isRunning();
    }

    public <T> T execute(Collection<?> keys, Supplier<T> operation) {
        return dispatcher.execute(keys, operation);
    }

    public void publish(Object key, OrionEvent event) {
        dispatcher.publish(key, event);
    }

    public void publishAndWait(Object key, OrionEvent event) {
        await(dispatcher.submit(key, event));
    }

    public void awaitIdle() {
        await(barrier());
    }

    protected CompletableFuture<Void> barrier() {
        return dispatcher.barrier();
    }

    private static void await(CompletableFuture<Void> completion) {
        try {
            completion.get(5, TimeUnit.SECONDS);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for events", failure);
        } catch (TimeoutException failure) {
            throw new IllegalStateException("Timed out waiting for event cascades", failure);
        } catch (ExecutionException failure) {
            throw new IllegalStateException("Event dispatch did not complete", failure);
        }
    }

    public <T extends OrionEvent> Subscription subscribe(Class<T> type, Consumer<? super T> handler) {
        Objects.requireNonNull(handler, "handler");
        return registrations.computeIfAbsent(type, ignored -> new EventListeners<>())
                .subscribe(event -> handler.accept(type.cast(event)));
    }

    private void dispatch(OrionEvent event) {
        EventListeners<OrionEvent> listeners = registrations.get(event.getClass());
        if (listeners != null) listeners.publish(event);
    }
}
