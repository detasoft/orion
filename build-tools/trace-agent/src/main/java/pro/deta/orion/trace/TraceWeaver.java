package pro.deta.orion.trace;

import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import net.bytebuddy.build.Plugin;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.method.ParameterDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatcher;

import static net.bytebuddy.matcher.ElementMatchers.*;

public final class TraceWeaver implements Plugin {
    private static final Map<String, Method> SUBMISSIONS = new HashMap<>();

    private final Map<String, Map<String, String>> rules = new HashMap<>();
    private final ClassFileLocator advice;

    public TraceWeaver(String file) throws IOException {
        // Closing a parallel javac class loader can close a shared JarURLConnection mid-read.
        Map<String, byte[]> classes = new HashMap<>();
        for (Class<?> type : List.of(Entry.class, AttributedEntry.class, Exit.class)) {
            String resource = "/" + type.getName().replace('.', '/') + ".class";
            URLConnection connection = type.getResource(resource).openConnection();
            connection.setUseCaches(false);
            try (InputStream input = connection.getInputStream()) {
                classes.put(type.getName(), input.readAllBytes());
            }
        }
        advice = new ClassFileLocator.Simple(classes);
        if (file == null || file.isBlank()) return;
        int lineNumber = 0;
        for (String line : Files.readAllLines(Path.of(file))) {
            lineNumber++;
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] sides = line.split("=", -1);
            String[] target = sides[0].strip().split("#", -1);
            if (sides.length != 2 || target.length != 2 || target[0].isBlank() || target[1].isBlank()) {
                throw new IllegalArgumentException(file + ":" + lineNumber + ": expected class#method = parameters");
            }
            String args = sides[1].strip().replaceAll("\\s*,\\s*", ",");
            if (!(args.isEmpty() || args.equals("*")
                    || args.matches("[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*"
                    + "(,[\\p{javaJavaIdentifierStart}][\\p{javaJavaIdentifierPart}]*)*"))) {
                throw new IllegalArgumentException(file + ":" + lineNumber + ": invalid argument list " + args);
            }
            if (rules.computeIfAbsent(target[0], ignored -> new HashMap<>()).putIfAbsent(target[1], args) != null) {
                throw new IllegalArgumentException(file + ":" + lineNumber + ": duplicate rule for " + sides[0]);
            }
        }
    }

    boolean rulesDiffer(TraceWeaver other, String className) {
        return !Objects.equals(rules.get(className), other.rules.get(className));
    }

    static {
        for (Method method : Tasks.class.getDeclaredMethods()) {
            if (method.getName().equals("execute") || method.getName().equals("submit")) {
                Type[] arguments = Type.getArgumentTypes(method);
                Type[] original = java.util.Arrays.copyOfRange(arguments, 1, arguments.length);
                String descriptor = Type.getMethodDescriptor(Type.getReturnType(method), original);
                SUBMISSIONS.put(method.getName() + descriptor, method);
            }
        }
    }

    @Override
    public boolean matches(TypeDescription type) {
        if (type.getName().startsWith("pro.deta.orion.trace.")
                || type.getDeclaredAnnotations().isAnnotationPresent(TraceOperation.Woven.class)) return false;
        return rules.containsKey(type.getName()) || type.getName().startsWith("pro.deta.orion.")
                || declaresMethod(isAnnotatedWith(named(TraceOperation.class.getName()))).matches(type);
    }

    @Override
    public DynamicType.Builder<?> apply(DynamicType.Builder<?> builder, TypeDescription type, ClassFileLocator locator) {
        return instrument(builder, type)
                .annotateType(AnnotationDescription.Builder.ofType(TraceOperation.Woven.class).build());
    }

    DynamicType.Builder<?> instrument(DynamicType.Builder<?> builder, TypeDescription type) {
        ElementMatcher.Junction<MethodDescription> root = isAnnotatedWith(named("org.junit.jupiter.api.Test")
                .or(named("org.junit.jupiter.params.ParameterizedTest"))
                .or(named("org.junit.jupiter.api.RepeatedTest")));
        ElementMatcher.Junction<MethodDescription> child = isAnnotatedWith(named(TraceOperation.class.getName()))
                .and(not(root)).and(not(isAbstract())).and(not(isNative()));
        ElementMatcher<MethodDescription> attributes = method -> {
            AnnotationDescription operation = method.getDeclaredAnnotations().ofType(TraceOperation.class);
            if (operation != null && operation.getValue("value").resolve(String[].class).length > 0) return true;
            for (ParameterDescription parameter : method.getParameters()) {
                if (parameter.getDeclaredAnnotations().isAnnotationPresent(TraceOperation.class)) return true;
            }
            return false;
        };
        Map<String, String> configured = rules.getOrDefault(type.getName(), Map.of());
        for (Map.Entry<String, String> rule : configured.entrySet()) {
            MethodList<?> methods = type.getDeclaredMethods().filter(isMethod().and(named(rule.getKey()))
                    .and(not(isBridge())).and(not(isAbstract())).and(not(isNative())));
            if (methods.size() != 1) {
                throw new IllegalArgumentException("Expected one concrete method for " + type.getName() + "#"
                        + rule.getKey() + ", found " + methods.size());
            }
            MethodDescription method = methods.getOnly();
            String args = rule.getValue();
            if (!args.isEmpty() && !args.equals("*")) {
                for (String arg : args.split(",")) {
                    if (method.getParameters().filter(named(arg)).isEmpty()) {
                        throw new IllegalArgumentException("Unknown trace parameter '" + arg + "' on " + method
                                + ". Check the name and compile with -parameters.");
                    }
                }
            }
            Advice.WithCustomMapping mapping = Advice.withCustomMapping().bind(TestRoot.class, root.matches(method));
            Class<?> entry = args.isEmpty() && !attributes.matches(method) ? Entry.class : AttributedEntry.class;
            builder = builder.visit(mapping.bind(RuleArgs.class, args)
                    .to(entry, Exit.class, advice).on(is(method)));
        }
        ElementMatcher<MethodDescription> fromFile = method -> configured.containsKey(method.getName());
        root = root.and(not(fromFile));
        child = child.and(not(fromFile));
        Advice.WithCustomMapping annotations = Advice.withCustomMapping().bind(RuleArgs.class, "");
        Advice.WithCustomMapping forTests = annotations.bind(TestRoot.class, true);
        Advice.WithCustomMapping forChildren = annotations.bind(TestRoot.class, false);
        return builder
                .visit(forTests.to(Entry.class, Exit.class, advice).on(root.and(not(attributes))))
                .visit(forChildren.to(Entry.class, Exit.class, advice).on(child.and(not(attributes))))
                .visit(forTests.to(AttributedEntry.class, Exit.class, advice).on(root.and(attributes)))
                .visit(forChildren.to(AttributedEntry.class, Exit.class, advice).on(child.and(attributes)))
                .visit(new AsmVisitorWrapper.ForDeclaredMethods().invokable(any(),
                        (owner, method, visitor, context, pool, writerFlags, readerFlags) ->
                                new SubmissionVisitor(visitor, pool)));
    }

    @Override
    public void close() {}

    private static final class SubmissionVisitor extends MethodVisitor {
        private final TypePool pool;

        SubmissionVisitor(MethodVisitor delegate, TypePool pool) {
            super(Opcodes.ASM9, delegate);
            this.pool = pool;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if ((opcode == Opcodes.INVOKEINTERFACE || opcode == Opcodes.INVOKEVIRTUAL)
                    && (name.equals("execute") || name.equals("submit"))) {
                Method helper = SUBMISSIONS.get(name + descriptor);
                if (helper != null) {
                    TypePool.Resolution receiver = pool.describe(owner.replace('/', '.'));
                    if (receiver.isResolved() && receiver.resolve().isAssignableTo(helper.getParameterTypes()[0])) {
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(Tasks.class), name,
                                Type.getMethodDescriptor(helper), false);
                        return;
                    }
                }
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }
    }

    @Retention(RetentionPolicy.RUNTIME)
    public @interface TestRoot {}

    @Retention(RetentionPolicy.RUNTIME)
    public @interface RuleArgs {}

    public static class Entry {
        @Advice.OnMethodEnter
        public static Spans.Span enter(@Advice.Origin("#t.#m") String name, @TestRoot boolean root) {
            return Spans.begin(name, root, "");
        }
    }

    public static class AttributedEntry {
        @Advice.OnMethodEnter
        public static Spans.Span enter(@Advice.Origin("#t.#m") String name, @TestRoot boolean root,
                @Advice.Origin Method method, @Advice.AllArguments Object[] args, @RuleArgs String selected) {
            return Spans.begin(name, root, Spans.inputAttributes(method, args, selected));
        }
    }

    public static class Exit {
        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter Spans.Span span, @Advice.Thrown Throwable error) {
            Spans.end(span, error);
        }
    }
}
