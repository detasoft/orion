# Orion Gradle build

Use JDK 21, the Cargo toolchain in `agent/session-host/rust-toolchain.toml`, and
the checked-in Gradle 9.8.2 wrapper. The supported native hosts are macOS and
Linux on ARM64 and x86-64. Invoke the wrapper from the repository root.

```sh
./gradle/gradlew -p gradle projects
./gradle/gradlew -p gradle build
./gradle/gradlew -p gradle :agent-protocol:test --tests '*SessionEventCodecTest'
./gradle/gradlew -p gradle :session-host:cargoTest :frontend-ui:npmTest
./gradle/gradlew -p gradle :schema:generateXmlSchema :pmd-rules:analyze -PpmdModule=:schema
```

Gradle writes to `gradle/build/<module>/`. The frontend runs the existing npm
scripts with Node 22.22.2 and the checked-in lockfile in a private workspace.
The Cargo tasks build the original crate with its locked dependencies and
place the release executable in `META-INF/orion/native/session-host/<target>/`.
JVM projects expose compile dependencies using `api`.

## Packaging

The server, AgentD, Git compatibility tool, and load-time trace agent produce
shaded archives under their respective `libs/` directories. The server also
provides a shell-executable JAR and a SHA-256 file.

```sh
./gradle/gradlew -p gradle :bootstrap:executableJar :agentd:shadowJar
gradle/build/bootstrap/libs/bootstrap-0.1.0-executable.jar --help
```

Install Eclipse Temurin 21, or pass its home to Gradle via
`-Porg.gradle.java.installations.paths=/path/to/temurin-21`, to build the host
distribution with the bundled runtime and redistribution notices.

```sh
./gradle/gradlew -p gradle :bootstrap:distributionArchive :bootstrap:distributionTest
```

Run JVM integration suites with `integrationTest` or with a module-qualified
task such as `:trace-agent:integrationTest`. The Maven/Make commands remain
the entry points for release publishing and start-up of external test services.

## Compile-time traces

`-PtraceWeave` enables Javac weaving using trace annotations and JUnit tests.
`-PtraceRules=/path/to/rules.txt` also enables weaving and supplies rules in the
existing `package.Class#method = parameter` format. Paths relative to the
repository root are accepted. Gradle writes test journals under each module's
`traces/<task-name>/`. Non-test applications can set
`-Dorion.trace.directory=/path/to/journal-directory` when they run.

```sh
./gradle/gradlew -p gradle :agent-protocol:test -PtraceRules=/path/to/rules.txt
mvn clean verify -f build-tools/javac-trace-plugin/reactor.pom.xml -Dmaven.build.cache.enabled=false
```

The standalone Maven reactor packages the Javac plugin and its dependencies.
To invoke the plugin directly, put its JAR and dependencies on the Javac
processor path alongside any annotation processors and pass `-parameters`
and a single compiler argument in this form:

```text
-Xplugin:OrionTrace <output-directory-URI> <rules-file-URI-or-> [<compile-classpath-URI> ...]
```

Each path is a file URI, so spaces can be encoded as `%20`. Compile from fresh
class output whenever the rules change.
