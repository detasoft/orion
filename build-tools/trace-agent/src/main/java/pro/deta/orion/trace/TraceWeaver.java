package pro.deta.orion.trace;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import net.bytebuddy.build.Plugin;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.ParameterDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatcher;

import static net.bytebuddy.matcher.ElementMatchers.*;

public final class TraceWeaver implements Plugin {
    private static final Map<String, Method> SUBMISSIONS = new HashMap<>();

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
        return type.getName().startsWith("pro.deta.orion.")
                || declaresMethod(isAnnotatedWith(named(TraceOperation.class.getName()))).matches(type);
    }

    @Override
    public DynamicType.Builder<?> apply(DynamicType.Builder<?> builder, TypeDescription type, ClassFileLocator locator) {
        return instrument(builder).annotateType(AnnotationDescription.Builder.ofType(TraceOperation.Woven.class).build());
    }

    static DynamicType.Builder<?> instrument(DynamicType.Builder<?> builder) {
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
        Advice.WithCustomMapping forTests = Advice.withCustomMapping().bind(TestRoot.class, true);
        Advice.WithCustomMapping forChildren = Advice.withCustomMapping().bind(TestRoot.class, false);
        return builder
                .visit(forTests.to(Entry.class, Exit.class).on(root.and(not(attributes))))
                .visit(forChildren.to(Entry.class, Exit.class).on(child.and(not(attributes))))
                .visit(forTests.to(AttributedEntry.class, Exit.class).on(root.and(attributes)))
                .visit(forChildren.to(AttributedEntry.class, Exit.class).on(child.and(attributes)))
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

    public static class Entry {
        @Advice.OnMethodEnter
        public static Spans.Span enter(@Advice.Origin("#t.#m") String name, @TestRoot boolean root) {
            return Spans.begin(name, root, "");
        }
    }

    public static class AttributedEntry {
        @Advice.OnMethodEnter
        public static Spans.Span enter(@Advice.Origin("#t.#m") String name, @TestRoot boolean root,
                @Advice.Origin Method method, @Advice.AllArguments Object[] args) {
            return Spans.begin(name, root, Spans.inputAttributes(method, args));
        }
    }

    public static class Exit {
        @Advice.OnMethodExit(onThrowable = Throwable.class)
        public static void exit(@Advice.Enter Spans.Span span, @Advice.Thrown Throwable error) {
            Spans.end(span, error);
        }
    }
}
