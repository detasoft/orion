# Test trace agent

Build the agent and run its integration test from the repository root:

```sh
./mvnw verify -pl :test-trace-agent -am
```

To trace ordinary tests, enable the `test-trace` Maven profile after building the agent JAR.
For example, to run the unit tests for one module and its reactor dependencies:

```sh
./mvnw test -Ptest-trace -pl :common -am -Dorion.trace.directory=/tmp/orion-traces
```

Surefire and Failsafe forked JVMs append to `spans.tsv` in the selected directory (default
`target/test-traces` at the repository root). Supply an absolute directory to share one journal
across modules. Rebuild the agent after changing it or cleaning its target directory. Override
`orion.trace.agent` to use an already-built agent JAR from another location.

For the agent's own two-JVM test, `make test-trace TRACE_DIR=/tmp/agent-it` saves the fixture journal,
JVM logs and report in the supplied directory. Each rerun replaces these fixture outputs.
Use `make test-trace-results TRACE_DIR=/tmp/agent-it` to display them. The default destination is
`tests/test-trace-agent/target/manual-traces/current`. Inside the module the aliases are `test` and
`results`. The leading `interrupted previous append` line is intentional fixture input.

The JVM root starts in premain. JUnit test, parameterized-test and repeated-test invocations are its
children. Inside a test, each method annotated with `@TraceOperation` records a nested span.
In Orion classes, instrumentation carries the submitting span through `Executor.execute` and
`ExecutorService.submit` for platform and virtual workers. Other asynchronous APIs need their own propagation.

Each start record (`S`) contains the class and method name. Select input values separately on each operation,
for example `@TraceOperation(args = {"ref", "depth"})` on `fetch(String ref, String oid, int depth)`.
S then includes `ref` and `depth` in the listed order. Plain `@TraceOperation` selects zero inputs.
Compile classes that select inputs with `javac -parameters` (Maven property `maven.compiler.parameters=true`).
Use `Spans.attribute("cache.hit", "true")` inside the operation to add a field to its E record.
Strings, primitive values and their boxed types are recorded by value. For other non-null arguments
the journal stores the runtime type and a JVM-local instance number, for example `byte[]@12`.
The same object keeps its number across spans. Distinct objects receive different numbers even
when their contents compare equal. Maps and arrays are never traversed for this identifier.
String attribute values, including JVM arguments, are limited to 128 UTF-16 code units before TSV
escaping. Longer values end with an ellipsis within the limit and preserve surrogate pairs.
A null value is rendered as `null`.

## Build-time weaving

The regular module JAR provides the Byte Buddy build plugin `pro.deta.orion.trace.TraceWeaver`.
It applies the same method advice and executor substitutions as the Java agent. Apply the plugin to
compiled classes and put the regular module JAR on the runtime classpath. Use one weaving mode per class.
Set `-Dorion.trace.directory=/tmp/orion-test-traces` for prewoven classes. Without premain the JVM
root starts at the first instrumented test. Both modes default to `target/test-traces`.

## Reading the journal

Each JVM prints the absolute journal path to stderr when it opens the file and appends to `spans.tsv` in the output directory using a random UUID prefix and local IDs.
Fields in each UTF-8 record are tab separated:

```text
kind  prefix  id  parent  monotonicNs  threadId  virtual  methodOrOutcome  [key=value ...]
```

Join start (`S`) and end (`E`) records by (prefix, id). ID 0 is the JVM root. An `S` record names its parent by local ID
or uses a dash for the JVM root. The root S records VM options reported by RuntimeMXBean in
launch order as `jvm.arg.0`, `jvm.arg.1`, etc. These can contain property values supplied with `-D`.
Arguments passed to the application's `main` are outside this list. E uses a dash for the parent and leaves the outcome empty on success or records the exception class. Timestamps can be
subtracted within one JVM. Percent escapes encode percent signs, tabs, line endings and equals signs.

Complete records end in CRLF. Each batch starts with a single LF to separate an interrupted
previous append. Skip empty lines and treat nonempty lines without a terminating CRLF as incomplete. Buffers flush after 16 KiB, every 100 ms while idle, and on orderly JVM shutdown.
Use a local filesystem supporting atomic append by concurrent writers. Each batch uses a single
append write. A short write or I/O error fails recording. Flush makes data visible to readers;
a killed JVM can lose buffered events, and an unmatched S means no E was observed.
