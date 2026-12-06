# Git compatibility exporter review

## 2. Publishing an export can replace an output directory created during verification

**Problem.** If the output is absent at the initial check and another process creates an empty
directory there before publication, the atomic move can replace it. A read-only audit of the
tool plus a Java file-operation check in an isolated temporary directory confirmed that
`Files.move(source, target, ATOMIC_MOVE)` replaces an existing empty target on macOS with
Corretto 21.0.2.

**Sources.** [The CLI](src/main/java/pro/deta/orion/git/compat/GitCompatibilityTool.java)
calls [`FileGitCompatibilityExporter.export`](src/main/java/pro/deta/orion/git/compat/FileGitCompatibilityExporter.java),
which checks the output before conversion and uses the atomic move after `git fsck`.
[`preservesAnExistingOutputDirectory`](src/test/java/pro/deta/orion/git/compat/FileGitCompatibilityExporterTest.java)
covers a directory with a marker present before export.

**Documented behavior and contract.** The [README](README.md) requires an absent output and
publishes the new repository only after verification. Preserving an occupied output path
is part of that contract. The staging directory name is incidental.

**Minimal repair.** Make the final publication enforce absence and publish the verified
directory as one operation on supported platforms, or reject publication where both
guarantees cannot be provided. Verify that a directory created between the opening check
and publication is preserved.

**Alternatives and consequences.** A second existence check only reduces the race window.
Reserving the output with an empty directory lets other processes observe an incomplete
output. Relaxing either requirement would change the documented CLI contract.

**Confidence.** High on the checked filesystem. Atomic move behavior for an existing target
depends on the filesystem provider.

**Priority signals.** Moderate importance because this can replace an independently created
directory, although the observed case is limited to empty directories. Moderate repair
effort because portable atomic publication and no replacement must both be established.
