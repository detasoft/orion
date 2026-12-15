# Orion Gradle build

Run `./gradlew` from the repository root. Outputs go to `gradle/build/<module>/`.
See [Development](../DEVELOPMENT.md) for prerequisites and tests.

## Dependency versions

Declare exported JVM dependencies with `api` in each module and set library versions in
[the BOM](../bom/build.gradle). The root build imports `:bom` for Java modules
and annotation processors. Import it separately for tool configurations such as
`antlrTool platform(project(':bom'))`.

Keep plugin versions in [build.gradle](../build.gradle) and Node and H2 versions
in [gradle.properties](../gradle.properties).

## Packaging

The [release guide](../docs/releasing.md) covers packaging and publishing.
To build and test the distribution, use Eclipse Temurin 21. If Gradle cannot
find it, pass `-Porg.gradle.java.installations.paths=/path/to/temurin-21`.

```sh
./gradlew :bootstrap:distributionArchive :bootstrap:distributionTest
```

## Compile-time traces

Use `-PtraceWeave` or `-PtraceRules=/path/to/rules.txt` to enable
[tracing](../build-tools/trace-agent/README.md). Test journals go to
`gradle/build/<module>/traces/<task-name>/`.

To invoke the plugin directly, put its JAR and dependencies on the Javac
processor path alongside any annotation processors and pass `-parameters`
and a single compiler argument in this form:

```text
-Xplugin:OrionTrace <output-directory-URI> <rules-file-URI-or-> [<compile-classpath-URI> ...]
```

Each path is a file URI, so spaces can be encoded as `%20`. Compile from fresh
class output whenever the rules change.
