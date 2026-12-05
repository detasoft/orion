# Orion tracing

The root Orion POM declares `pro.deta.orion:trace-runtime` as a compile dependency.
Its annotation, context propagation and journal writer require only the JDK.
The separate `pro.deta.orion:trace-agent` artifact owns bytecode transformation.

Package the agent for load-time instrumentation:

```sh
./mvnw package -pl :trace-agent -am
```

After building the agent, enable it on the standard Make test goals:

```sh
make test TRACE=1
make test TRACE=/tmp/orion-traces MODULE=core/common TEST=DecisionRequiredExceptionTest
make test-all TRACE=1 MODULE=build-tools/trace-agent TEST=TraceAgentIT
```

`TRACE=1` writes to `target/test-traces/spans.tsv` at the repository root.
A directory supplied as `TRACE` selects the destination for all forked test JVMs.
Relative paths are resolved from the directory where Make runs.

For direct Maven invocations use `-Ptrace`, optionally with `-Dorion.trace.directory=/tmp/orion-traces`.
Rebuild the agent after changing it or cleaning its target directory. Override `orion.trace.agent`
to use an already-built agent JAR from another location.

The JVM root starts in premain. JUnit test, parameterized-test and repeated-test invocations are its
children. An instrumented `@TraceOperation` method is a child of the current span or, for a
top-level application operation, of the JVM root. Existing JUnit tests need no source changes.
In Orion classes, instrumentation carries the submitting span through `Executor.execute` and
`ExecutorService.submit` for platform and virtual workers. Other asynchronous APIs need their own propagation.

Each start record (`S`) contains the class and method name. Mark selected parameters with `@TraceOperation`,
for example `@TraceOperation void fetch(@TraceOperation String ref, String oid, @TraceOperation int depth)`.
The equivalent method annotation is `@TraceOperation({"ref", "depth"})`. Both forms record the selected
parameters once in declaration order. Use `@TraceOperation("*")` on a method to record every argument.
A bare method annotation with no marked parameters records only the span.
Compile classes that select inputs with `javac -parameters` (Maven property `maven.compiler.parameters=true`).
Use `Spans.attribute("cache.hit", "true")` inside the operation to add a field to its E record.
Strings, primitive values and their boxed types are recorded by value. A `Traceable` supplies its value via `traceValue()`.
Collections list their elements in iteration order using the same formatting rules, for example
`updates=[refs/heads/main, refs/tags/v1]`. For other non-null arguments
the journal stores the runtime type and a JVM-local instance number, for example `byte[]@12`.
The same object keeps its number across spans. Distinct objects receive different numbers even
when their contents compare equal. Maps and arrays are never traversed for this identifier.
String attribute values, including JVM arguments, are limited to 128 UTF-16 code units before TSV
escaping. Longer values end with an ellipsis within the limit and preserve surrogate pairs.
A null value is rendered as `null`.

## Build-time weaving

From the repository root, build the distribution or an individual component. Maven builds the transformer
in the same reactor as a dependency of the Byte Buddy plugin:

```sh
./mvnw package -Pdist,trace-weave -pl core/bootstrap -am
./mvnw package -Ptrace-weave -pl :agent-protocol -am
```

The profile weaves production classes at `process-classes` and test classes at `process-test-classes`.
Its artifacts live in each participating module's `target/trace-weave/`. A class marker prevents
duplicate instrumentation. Run the woven application normally, with its regular dependencies including
`trace-runtime`. The first traced method opens the journal. Set
`-Dorion.trace.directory=/absolute/output/path` to choose its directory.
The alternative load-time mode uses `-javaagent:/path/to/trace-agent-VERSION-agent.jar=/absolute/output/path`.
Both modes instrument Orion classes and classes in other packages that declare a `@TraceOperation` method.

## External method rules

Use the same UTF-8 rules file at JVM startup or when weaving a distribution.
For example, `build-tools/trace-agent/git.trace` selects an unannotated Git proxy method:

```text
pro.deta.orion.git.proxy.ProxyNativeGitRepository#publishUpdates = updates, atomic
```

Use the binary class name (including `$` for nested classes) and the name of a unique concrete method
declared by that class. A comma-separated list selects parameter names, `*` selects all parameters,
and an empty right-hand side selects just the span. Blank lines and lines starting with `#` are ignored.
File and annotation selections are combined into one span in parameter declaration order.
Compile classes with `-parameters` to record named arguments. Rules for classes outside the current
module or never loaded by the application have no effect.

For an ordinary distribution, launch with the packaged agent and an absolute rules path:

```sh
./mvnw package -pl :trace-agent -am
rules="$PWD/build-tools/trace-agent/git.trace"
agent="$PWD/build-tools/trace-agent/target/trace-agent-1.0-SNAPSHOT-agent.jar"
JAVA_OPTS="-Dorion.trace.rules=$rules -javaagent:$agent=/tmp/orion-traces" ./orion/bin/orion run
```

For build-time weaving, pass the same file to Maven. Use a clean build when changing rules so every
class is instrumented from its original bytecode:

```sh
./mvnw clean package -Pdist,trace-weave -pl core/bootstrap -am \
  -Dorion.trace.rules="$PWD/build-tools/trace-agent/git.trace"
```

The load-time agent reads the file at startup. After editing it, call
`pro.deta.orion.trace.TraceAgent.reload()` inside the same JVM. The call returns the number of loaded
classes retransformed. Future class loads use the updated rules. Invocations already on the stack
finish with their original instrumentation. Removing a file rule preserves annotation-based spans.
Reload requires a retransformation-capable JVM and reports errors to its caller. The file is read
on explicit reload; there is no file watcher.

The woven application runs with its rules embedded. Already woven classes keep their build-time
selection when an agent is also present.

### SSH administration

`make run-server` initializes `target/server-traces/git.trace` from the checked-in sample on first start.
Edit a local UTF-8 rules file and upload it over an authenticated SSH exec channel:

```sh
ssh -T -p 8022 root@localhost trace-upload < build-tools/trace-agent/git.trace
ssh -T -p 8022 root@localhost trace-reload
```

Both commands require the application ADMIN grant. Upload reads up to 64 KiB from stdin, applies the
rules and atomically replaces the server's configured file. Empty input clears the file rules.
Reload rereads the existing server file after a local edit. Successful commands report the number of
loaded classes retransformed.

## Reading the journal

Run `make trace-tree` to display the spans and their inclusive elapsed times.
Select a journal with `TRACE=/path/to/directory` or `JOURNAL=/path/to/file`.
`SPAN=prefix/id` selects one subtree; a local ID selects matches across JVMs, and a method name
substring selects matching subtrees. Open spans display `open`.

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
