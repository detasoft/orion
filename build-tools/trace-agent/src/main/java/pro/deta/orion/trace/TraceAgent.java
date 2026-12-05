package pro.deta.orion.trace;

import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import net.bytebuddy.agent.builder.AgentBuilder;

public final class TraceAgent {
    public static void premain(String outputDirectory, Instrumentation instrumentation) throws Exception {
        Spans.open(Path.of(outputDirectory == null ? "target/test-traces" : outputDirectory));
        TraceWeaver weaver = new TraceWeaver(System.getProperty("orion.trace.rules"));
        new AgentBuilder.Default()
                .disableClassFormatChanges()
                .with(AgentBuilder.Listener.StreamWriting.toSystemError().withErrorsOnly())
                .type(weaver)
                .transform((builder, type, loader, module, domain) -> weaver.instrument(builder, type))
                .installOn(instrumentation);
    }
}
