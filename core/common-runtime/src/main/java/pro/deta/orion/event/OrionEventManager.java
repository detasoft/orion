package pro.deta.orion.event;

import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import pro.deta.orion.event.type.EventDispatcher;
import pro.deta.orion.event.type.OrionEvent;
import pro.deta.orion.lifecycle.state.ServiceLifecycleStateMachineAdapter;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Routes events by concrete type and source in registration order. Equal publication keys serialize
 * entire cascades across event types. Handlers on different stripes may run concurrently.
 */
@Singleton
@Slf4j
public class OrionEventManager implements ServiceLifecycleStateMachineAdapter.ServiceLifecycle {
    private final EventDispatcher dispatcher = new EventDispatcher(512, this::dispatch);
    private final ConcurrentHashMap<Route, Map<Object, Consumer<OrionEvent>>> registrations
            = new ConcurrentHashMap<>();

    @Inject
    public OrionEventManager() {}

    public OrionEvents forTarget(Object target) {
        return new OrionEvents(this, Objects.requireNonNull(target, "target"));
    }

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

    <T extends OrionEvent> void subscribe(
            Class<T> type, Object source, Object target, Consumer<? super T> handler) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(handler, "handler");
        registrations.compute(new Route(type, source), (route, targets) -> {
            Map<Object, Consumer<OrionEvent>> updated = targets == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(targets);
            updated.putIfAbsent(target, event -> handler.accept(type.cast(event)));
            return updated;
        });
    }

    void unsubscribe(Object source, Object target) {
        for (Route route : registrations.keySet()) {
            if (Objects.equals(route.source(), source)) removeTarget(route, target);
        }
    }

    void unsubscribe(Class<? extends OrionEvent> type, Object source, Object target) {
        removeTarget(new Route(type, source), target);
    }

    private void removeTarget(Route route, Object target) {
        registrations.computeIfPresent(route, (key, targets) -> {
            Map<Object, Consumer<OrionEvent>> updated = new LinkedHashMap<>(targets);
            updated.remove(target);
            return updated.isEmpty() ? null : updated;
        });
    }

    private void dispatch(OrionEvent event) {
        Map<Object, Consumer<OrionEvent>> targets = registrations.get(
                new Route(event.getClass(), event.source()));
        if (targets == null) return;
        for (Consumer<OrionEvent> target : targets.values()) {
            try {
                target.accept(event);
            } catch (RuntimeException failure) {
                log.warn("Event handler failed for {}", event, failure);
            }
        }
    }

    private record Route(Class<? extends OrionEvent> type, Object source) {
        private Route {
            Objects.requireNonNull(type, "type");
        }
    }
}
