package pro.deta.orion.trace;

/** Supplies a compact, non-null value suitable for recording in a span. */
public interface Traceable {
    String traceValue();
}
