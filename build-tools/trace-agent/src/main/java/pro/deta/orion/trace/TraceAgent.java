package pro.deta.orion.trace;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.lang.instrument.Instrumentation;
import java.lang.instrument.UnmodifiableClassException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.utility.JavaModule;

public final class TraceAgent implements TraceRulesControl {
    private static Instrumentation jvm;
    private static String rulesFile;
    private static volatile Revision active;

    public static synchronized void premain(String outputDirectory, Instrumentation instrumentation) throws Exception {
        rulesFile = System.getProperty("orion.trace.rules");
        active = new Revision(rulesFile);
        Spans.open(Path.of(outputDirectory == null ? "target/test-traces" : outputDirectory));
        instrumentation.addTransformer(new ClassFileTransformer() {
            @Override
            public byte[] transform(Module module, ClassLoader loader, String name, Class<?> loaded,
                    ProtectionDomain domain, byte[] bytes) throws IllegalClassFormatException {
                return active.transformer.transform(module, loader, name, loaded, domain, bytes);
            }
        }, instrumentation.isRetransformClassesSupported());
        jvm = instrumentation;
    }

    /** Rereads the startup rules file and returns the number of loaded classes retransformed. */
    public static synchronized int reload() throws IOException, UnmodifiableClassException {
        return apply(new Revision(configuredFile().toString()), null);
    }

    @Override
    public int reloadRules() throws IOException, UnmodifiableClassException {
        return reload();
    }

    @Override
    public int uploadRules(byte[] contents) throws IOException, UnmodifiableClassException {
        synchronized (TraceAgent.class) {
            Path target = configuredFile();
            Path staged = Files.createTempFile(target.getParent(), ".trace-rules-", ".tmp");
            try {
                Files.write(staged, contents);
                return apply(new Revision(staged.toString()), staged);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    private static Path configuredFile() {
        if (jvm == null || !jvm.isRetransformClassesSupported()) {
            throw new IllegalStateException("Start the trace agent on a JVM supporting retransformation");
        }
        if (rulesFile == null || rulesFile.isBlank()) throw new IllegalStateException("No orion.trace.rules file");
        return Path.of(rulesFile).toAbsolutePath();
    }

    private static int apply(Revision next, Path staged) throws IOException, UnmodifiableClassException {
        Revision previous = active;
        next.checking = true;
        active = next;
        try {
            int count = retransformChanged(previous, next);
            if (next.failure != null) throw new IllegalArgumentException("Cannot apply trace rules", next.failure);
            if (staged != null) {
                Files.move(staged, configuredFile(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
            return count;
        } catch (IOException | RuntimeException | LinkageError | UnmodifiableClassException error) {
            active = previous;
            try {
                retransformChanged(next, previous);
            } catch (RuntimeException | LinkageError | UnmodifiableClassException rollback) {
                error.addSuppressed(rollback);
            }
            throw error;
        } finally {
            next.checking = false;
        }
    }

    private static int retransformChanged(Revision old, Revision replacement) throws UnmodifiableClassException {
        Set<Class<?>> processed = new HashSet<>();
        List<Class<?>> changed = new ArrayList<>();
        do {
            changed.clear();
            for (Class<?> type : jvm.getAllLoadedClasses()) {
                if (old.weaver.rulesDiffer(replacement.weaver, type.getName())
                        && !type.isAnnotationPresent(TraceOperation.Woven.class) && processed.add(type)) {
                    if (!jvm.isModifiableClass(type)) throw new UnmodifiableClassException(type.getName());
                    changed.add(type);
                }
            }
            if (!changed.isEmpty()) jvm.retransformClasses(changed.toArray(Class<?>[]::new));
            // Resolving a class during transformation can load another target without invoking its transformer.
        } while (!changed.isEmpty());
        return processed.size();
    }

    private static final class Revision extends AgentBuilder.Listener.Adapter {
        final TraceWeaver weaver;
        final ClassFileTransformer transformer;
        volatile boolean checking;
        volatile Throwable failure;

        Revision(String file) throws IOException {
            weaver = new TraceWeaver(file);
            transformer = new AgentBuilder.Default()
                    .disableClassFormatChanges()
                    .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
                    .with(this)
                    .type(weaver)
                    .transform((builder, type, loader, module, domain) -> weaver.instrument(builder, type))
                    .makeRaw();
        }

        @Override
        public void onError(String name, ClassLoader loader, JavaModule module, boolean loaded, Throwable error) {
            if (checking) failure = error;
        }
    }
}
