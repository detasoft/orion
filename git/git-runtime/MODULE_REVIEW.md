# Git runtime review

## 1. The bootstrap secret test relies on private field layout

**Problem.** `resolvesEnvironmentAndClearsOwnedCharacters` reads a private field by name
through reflection. A change to the internal storage can fail the test even if callers
still receive an isolated copy and closing still clears and disables the secret.

**Sources.** [The test and its `ownedValue` helper](src/test/java/pro/deta/orion/git/proxy/BootstrapSecretResolverTest.java)
reflect on [`BootstrapSecret`](src/main/java/pro/deta/orion/git/proxy/BootstrapSecret.java).
[`BootstrapGitTransportFactory`](src/main/java/pro/deta/orion/git/proxy/BootstrapGitTransportFactory.java)
obtains a copy through the supported API and closes the temporary secret through
try-with-resources.

**Documented behavior and contract.** No external documentation requires a field layout.
The [implementation](src/main/java/pro/deta/orion/git/proxy/BootstrapSecret.java) owns its
copy, wipes it on close, and rejects subsequent reads. Preserve the wipe independently of
how storage is represented.

**Minimal repair.** Cover resolution, copy isolation, and rejection after close through
`copy` and `close`. Keep the wipe in the owner. Where caller-owned buffers already enter
the supported API, test their observable cleanup at that boundary, as the same
test class does for the decode scratch buffer.

**Alternatives and consequences.** A test-only accessor preserves the same coupling.
Black-box API tests cannot establish the contents of inaccessible storage after close.

**Confidence.** High. The helper specifically requires a private field named `value`.

**Priority signals.** Low production impact because the violation is in a test. Easy repair
because the supported operations already exist and no production seam is needed.
