# Git S3 storage review

## 1. Configured storage shutdown can deadlock with repository routing

**Problem.** A configured operation can hold the transport read lock while waiting to enter
the configured factory monitor. Concurrent shutdown holds that monitor while waiting for the
transport write lock. Neither side can advance, even when S3 responds promptly.

**Sources.** [The configured factory](src/main/java/pro/deta/orion/git/s3/ConfiguredNativeGitRepositoryFactory.java)
takes the monitor first in `close`, but takes the read lock first in `activate`,
`repositoryNames`, and `withFactory` when they reach the synchronized factory state.
[`S3Transport`](src/main/java/pro/deta/orion/git/s3/S3Transport.java) owns the read/write lock.
[Runtime activation](../../core/bootstrap/src/main/java/pro/deta/orion/component/OrionRuntimeModule.java)
also calls the configured backend directly. The outer repository provider serializes its own
calls against close. [The configured storage tests](src/test/java/pro/deta/orion/git/s3/ConfiguredS3StorageTest.java)
and [transport shutdown test](src/test/java/pro/deta/orion/git/s3/S3TransportTest.java)
exercise the layers separately.

**Documented behavior and contract.** The [backend README](README.md#persistence-and-failure-boundaries)
describes allowing existing work to finish and rejecting new work on close. The monitor
itself is an implementation detail.

**Minimal repair.** Under the factory monitor, mark the factory closed and detach the owned
factories. Release the monitor before closing resources and waiting for transport shutdown.
Keep cleanup ownership and failure handling explicit. Verify the configured boundary with
an active operation overlapping shutdown and a subsequent call rejected after close.

**Alternatives and consequences.** A single transport lifecycle lock could establish one lock
order throughout the class, but would also change how factory state and activation are guarded.
Increasing SDK timeouts has no effect on a lock cycle.

**Confidence.** High for the lock cycle at the configured backend boundary. The outer provider
narrows the overlap in the normal request path.

**Priority signals.** High importance because shutdown can hang indefinitely. Moderate repair
effort because the change is local and needs a concurrency check at the owning boundary.
