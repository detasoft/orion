package pro.deta.orion.event.type;

import lombok.Getter;

import java.time.Instant;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * A domain event routed by concrete class and source. During synchronous handling, publish adds
 * a child to the current stripe's FIFO cascade. Only the active handler thread may do this.
 */
public abstract class OrionEvent {
    @Getter
    private final Instant createdAt = Instant.now();
    private volatile EventDispatcher.Stripe active;

    public Object source() {
        return null;
    }

    public final void publish(OrionEvent child) {
        EventDispatcher.Stripe stripe = active;
        if (stripe == null || stripe.worker != Thread.currentThread()) {
            throw new IllegalStateException("Only a handler can publish a child event");
        }
        stripe.pending.addLast(Objects.requireNonNull(child, "child"));
    }

    final void dispatch(EventDispatcher.Stripe stripe, Consumer<OrionEvent> handler) {
        active = stripe;
        try {
            handler.accept(this);
        } finally {
            active = null;
        }
    }

    @Override
    public final String toString() {
        StringBuilder sb = new StringBuilder(getClass().getSimpleName());
        sb.append("{createdAt=").append(createdAt);
        appendToStringFields(sb);
        sb.append('}');
        return sb.toString();
    }

    protected void appendToStringFields(StringBuilder sb) {
    }
}
