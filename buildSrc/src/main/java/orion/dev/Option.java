package orion.dev;

import java.util.Objects;
import java.util.function.Function;

public final class Option<T, A> {
    private final Class<T> type;
    private final Function<T, A> bind;

    Option(Class<T> type, Function<T, A> bind) {
        this.type = type;
        this.bind = bind;
    }

    public A value(T value) {
        return bind.apply(type.cast(Objects.requireNonNull(value)));
    }
}
