package pro.deta.orion.trace;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** Records a span for each invocation when the class is instrumented. */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.PARAMETER})
public @interface TraceOperation {
    /** Parameter names to record, or "*" for all parameters. On a parameter, use the bare annotation. */
    String[] value() default {};

    /** Marks class files instrumented by the agent or the build plugin. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    @interface Woven {}
}
