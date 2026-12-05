package pro.deta.orion.trace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.StringJoiner;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

public final class Spans {
    private static final Map<Thread, Span> CURRENT = Collections.synchronizedMap(new HashMap<>());
    private static final AtomicLong IDS = new AtomicLong();
    private static final String PREFIX = UUID.randomUUID().toString();
    private static final int MAX_STRING_LENGTH = 128;
    private static final int BUFFER_SIZE = 16384;
    private static final ByteArrayOutputStream buffer = new ByteArrayOutputStream(BUFFER_SIZE);
    private static FileChannel journal;
    private static UncheckedIOException failure;
    private static boolean closed;

    public static final class Span {
        final long id;
        final Span previous;
        private StringBuilder attributes;

        Span(long id, Span previous) {
            this.id = id;
            this.previous = previous;
        }
    }

    static synchronized void open(Path directory) throws IOException {
        if (journal != null) return;
        Files.createDirectories(directory);
        Path file = directory.resolve("spans.tsv").toAbsolutePath().normalize();
        journal = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
        System.err.println("Span journal: " + file);
        List<String> arguments = ManagementFactory.getRuntimeMXBean().getInputArguments();
        StringBuilder fields = new StringBuilder();
        for (int i = 0; i < arguments.size(); i++) {
            appendField(fields, "jvm.arg." + i, limitString(arguments.get(i)));
        }
        event("S", 0, "-", "JVM", fields.toString());
        Timer timer = new Timer("span journal flush", true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() { flush(); }
        }, 100, 100);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            synchronized (Spans.class) {
                timer.cancel();
                event("E", 0, "-", "", "");
                flush();
                closed = true;
                try {
                    journal.close();
                } catch (IOException error) {
                    throw new UncheckedIOException(error);
                }
            }
        }));
    }

    private static synchronized void flush() {
        if (failure != null) throw failure;
        if (buffer.size() == 0) return;
        ByteBuffer bytes = ByteBuffer.wrap(buffer.toByteArray());
        try {
            journal.write(bytes);
            if (bytes.hasRemaining()) throw new IOException("Short append to span journal");
            buffer.reset();
        } catch (IOException error) {
            failure = new UncheckedIOException(error);
            throw failure;
        }
    }

    private static String escape(String value) {
        return value.replace("%", "%25").replace("\t", "%09").replace("\r", "%0D")
                .replace("\n", "%0A").replace("=", "%3D");
    }

    private static synchronized void event(String kind, long id, String parent, String value, String attributes) {
        if (closed) throw new IllegalStateException("Span journal is closed");
        if (failure != null) throw failure;
        Thread thread = Thread.currentThread();
        String line = kind + "\t" + PREFIX + "\t" + id + "\t" + parent + "\t" + System.nanoTime()
                + "\t" + thread.threadId() + "\t" + thread.isVirtual() + "\t" + escape(value) + attributes + "\r\n";
        // Start each append on a fresh line so a partial previous append cannot absorb a valid record.
        if (buffer.size() == 0) buffer.write('\n');
        buffer.writeBytes(line.getBytes(StandardCharsets.UTF_8));
        if (buffer.size() >= BUFFER_SIZE) flush();
    }

    public static Span begin(String method, boolean root, String attributes) {
        Span previous = current();
        try {
            open(Path.of(System.getProperty("orion.trace.directory", "target/test-traces")));
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        Span span = new Span(IDS.incrementAndGet(), previous);
        event("S", span.id, root || previous == null ? "0" : Long.toString(previous.id), method, attributes);
        restore(span);
        return span;
    }

    public static String inputAttributes(Method method, Object[] arguments, String selected) {
        StringBuilder fields = new StringBuilder();
        TraceOperation operation = method.getAnnotation(TraceOperation.class);
        Set<String> names = operation == null ? new HashSet<>() : new HashSet<>(Arrays.asList(operation.value()));
        if (!selected.isEmpty()) Collections.addAll(names, selected.split(","));
        boolean all = names.remove("*");
        Parameter[] parameters = method.getParameters();
        for (int index = 0; index < parameters.length; index++) {
            Parameter parameter = parameters[index];
            if (names.remove(parameter.getName()) || all || parameter.isAnnotationPresent(TraceOperation.class)) {
                if (!parameter.isNamePresent()) {
                    throw new IllegalArgumentException("Compile " + method + " with -parameters to use @TraceOperation");
                }
                appendField(fields, parameter.getName(), argumentValue(arguments[index], null));
            }
        }
        if (!names.isEmpty()) throw new IllegalArgumentException("Unknown trace parameters " + names
                + " on " + method + ". Check the names and compile with -parameters.");
        return fields.toString();
    }

    private static String limitString(String value) {
        if (value.length() <= MAX_STRING_LENGTH) return value;
        int end = MAX_STRING_LENGTH - 1;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end) + "…";
    }

    private static String argumentValue(Object value, IdentityHashMap<Collection<?>, Boolean> ancestors) {
        if (value instanceof Traceable traceable) return limitString(traceable.traceValue());
        if (value instanceof Collection<?> items) {
            if (ancestors == null) ancestors = new IdentityHashMap<>();
            if (ancestors.put(items, true) != null) return "(this Collection)";
            StringJoiner elements = new StringJoiner(", ", "[", "]");
            for (Object item : items) elements.add(argumentValue(item, ancestors));
            ancestors.remove(items);
            return elements.toString();
        }
        if (value instanceof String text) return limitString(text);
        if (value == null || value instanceof Boolean || value instanceof Character
                || value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long
                || value instanceof Float || value instanceof Double) {
            return String.valueOf(value);
        }
        return value.getClass().getTypeName() + "@" + ObjectIds.id(value);
    }

    private static void appendField(StringBuilder target, String key, String value) {
        target.append('\t').append(escape(key)).append('=').append(escape(value));
    }

    public static void attribute(String key, String value) {
        Span span = current();
        if (span == null) return;
        synchronized (span) {
            if (span.attributes == null) span.attributes = new StringBuilder();
            appendField(span.attributes, key, limitString(String.valueOf(value)));
        }
    }

    static Span current() {
        return CURRENT.get(Thread.currentThread());
    }

    static void restore(Span span) {
        if (span == null) CURRENT.remove(Thread.currentThread());
        else CURRENT.put(Thread.currentThread(), span);
    }

    public static void end(Span span, Throwable error) {
        if (span == null) return;
        restore(span.previous);
        synchronized (span) {
            event("E", span.id, "-", error == null ? "" : error.getClass().getName(),
                    span.attributes == null ? "" : span.attributes.toString());
        }
    }
}
