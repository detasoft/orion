package pro.deta.orion.trace;

import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

public final class Tasks {
    private static Runnable capture(Runnable task) {
        Objects.requireNonNull(task);
        Spans.Span parent = Spans.current();
        if (parent == null) return task;
        return () -> {
            Spans.Span previous = Spans.current();
            Spans.restore(parent);
            try {
                task.run();
            } finally {
                Spans.restore(previous);
            }
        };
    }

    public static void execute(Executor executor, Runnable task) {
        executor.execute(capture(task));
    }

    public static Future<?> submit(ExecutorService executor, Runnable task) {
        return executor.submit(capture(task));
    }

    public static <T> Future<T> submit(ExecutorService executor, Runnable task, T value) {
        return executor.submit(capture(task), value);
    }

    public static <T> Future<T> submit(ExecutorService executor, Callable<T> task) {
        Objects.requireNonNull(task);
        Spans.Span parent = Spans.current();
        if (parent == null) return executor.submit(task);
        return executor.submit(() -> {
            Spans.Span previous = Spans.current();
            Spans.restore(parent);
            try {
                return task.call();
            } finally {
                Spans.restore(previous);
            }
        });
    }
}
