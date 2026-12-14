# Orion Gradle build

Use JDK 21, the Cargo toolchain in `agent/session-host/rust-toolchain.toml`, and
the checked-in Gradle 9.8.2 wrapper. The supported native hosts are macOS and
Linux on ARM64 and x86-64. Invoke the wrapper from the repository root.

```sh
./gradlew projects
./gradlew build
./gradlew :agent-protocol:test --tests '*SessionEventCodecTest'
./gradlew :session-host:cargoTest :frontend-ui:npmTest
./gradlew :schema:generateXmlSchema :pmd-rules:analyze -PpmdModule=:schema
```

Each module has its own `build.gradle`.
Gradle writes to `gradle/build/<module>/`. The frontend runs the existing npm
scripts with Node 22.22.2 and the checked-in lockfile in a private workspace.
The Cargo tasks build the original crate with its locked dependencies and
place the release executable in `META-INF/orion/native/session-host/<target>/`.
JVM projects expose compile dependencies using `api`.

## Dependency versions

Declare external libraries by group and artifact in each module, for example
`testImplementation 'org.assertj:assertj-core'`. Set the version once in
`bom/build.gradle`. A constraint selects a version only when a dependency is present.

The root build imports `:bom` for Java modules and their annotation processors.
For a separate tool configuration, import the platform in that configuration
as well, for example `antlrTool platform(project(':bom'))`.
Keep plugin versions in the root build. Use `gradle.properties` for the Node
toolchain and the H2 version shared by the platform and distribution notices.

## Packaging

The server, AgentD, Git compatibility tool, and load-time trace agent produce
shaded archives under their respective `libs/` directories. The server also
provides a shell-executable JAR and a SHA-256 file.

```sh
./gradlew :bootstrap:executableJar :agentd:shadowJar
gradle/build/bootstrap/libs/bootstrap-0.1.0-executable.jar --help
```

Install Eclipse Temurin 21, or pass its home to Gradle via
`-Porg.gradle.java.installations.paths=/path/to/temurin-21`, to build the host
distribution with the bundled runtime and redistribution notices.

```sh
./gradlew :bootstrap:distributionArchive :bootstrap:distributionTest
```

Run JVM integration suites with `integrationTest` or with a module-qualified
task such as `:trace-agent:integrationTest`. Use `make integration-test` to
start external test services and `make publish-github` for release publishing.

## Compile-time traces

`-PtraceWeave` enables Javac weaving using trace annotations and JUnit tests.
`-PtraceRules=/path/to/rules.txt` also enables weaving and supplies rules in the
existing `package.Class#method = parameter` format. Paths relative to the
repository root are accepted. Gradle writes test journals under each module's
`traces/<task-name>/`. Non-test applications can set
`-Dorion.trace.directory=/path/to/journal-directory` when they run.

```sh
./gradlew :agent-protocol:test -PtraceRules=/path/to/rules.txt
./gradlew :javac-trace-plugin:build
```

To invoke the plugin directly, put its JAR and dependencies on the Javac
processor path alongside any annotation processors and pass `-parameters`
and a single compiler argument in this form:

```text
-Xplugin:OrionTrace <output-directory-URI> <rules-file-URI-or-> [<compile-classpath-URI> ...]
```

Each path is a file URI, so spaces can be encoded as `%20`. Compile from fresh
class output whenever the rules change.
