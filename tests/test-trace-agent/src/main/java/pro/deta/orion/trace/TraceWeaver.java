package pro.deta.orion.trace;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.asm.MemberSubstitution;
import net.bytebuddy.build.Plugin;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatcher;

import static net.bytebuddy.matcher.ElementMatchers.*;

public final class TraceWeaver implements Plugin {
    @Override
    public boolean matches(TypeDescription type) {
        return type.getName().startsWith("pro.deta.orion.") && !type.getName().startsWith("pro.deta.orion.trace.");
    }

    @Override
    public DynamicType.Builder<?> apply(DynamicType.Builder<?> builder, TypeDescription type, ClassFileLocator locator) {
        try {
            return weave(builder);
        } catch (NoSuchMethodException error) {
            throw new IllegalStateException(error);
        }
    }

    @Override
    public void close() {}

    private static DynamicType.Builder<?> weave(DynamicType.Builder<?> builder) throws NoSuchMethodException {
        ElementMatcher.Junction<MethodDescription> root = isAnnotatedWith(named("org.junit.jupiter.api.Test")
                .or(named("org.junit.jupiter.params.ParameterizedTest"))
                .or(named("org.junit.jupiter.api.RepeatedTest")));
        MemberSubstitution calls = MemberSubstitution.relaxed()
                .method(named("execute").and(isDeclaredBy(isSubTypeOf(Executor.class))).and(takesArguments(Runnable.class)))
                .replaceWith(Tasks.class.getMethod("execute", Executor.class, Runnable.class));
        for (Class<?> task : new Class<?>[]{Runnable.class, Callable.class}) {
            calls = calls.method(named("submit").and(isDeclaredBy(isSubTypeOf(ExecutorService.class)))
                            .and(takesArguments(task)))
                    .replaceWith(Tasks.class.getMethod("submit", ExecutorService.class, task));
        }
        calls = calls.method(named("submit").and(isDeclaredBy(isSubTypeOf(ExecutorService.class)))
                        .and(takesArguments(Runnable.class, Object.class)))
                .replaceWith(Tasks.class.getMethod("submit", ExecutorService.class, Runnable.class, Object.class));

        ElementMatcher.Junction<MethodDescription> child = isAnnotatedWith(named(TraceOperation.class.getName()))
                .and(not(root)).and(not(isAbstract())).and(not(isNative()));
        ElementMatcher<MethodDescription> attributes = method -> {
            AnnotationDescription annotation = method.getDeclaredAnnotations().ofType(TraceOperation.class);
            return annotation != null && annotation.getValue("args").resolve(String[].class).length > 0;
        };
        Advice.WithCustomMapping forTests = Advice.withCustomMapping().bind(TestRoot.class, true);
        Advice.WithCustomMapping forChildren = Advice.withCustomMapping().bind(TestRoot.class, false);
        return builder
                .visit(forTests.to(Entry.class, Exit.class).on(root.and(not(attributes))))
                .visit(forChildren.to(Entry.class, Exit.class).on(child.and(not(attributes))))
                .visit(forTests.to(AttributedEntry.class, Exit.class).on(root.and(attributes)))
                .visit(forChildren.to(AttributedEntry.class, Exit.class).on(child.and(attributes)))
                .visit(calls.on(isMethod().or(isConstructor()).or(isTypeInitializer())));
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
