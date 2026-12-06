# Module review: core/common-runtime

## 2. Publishing a revision under the commit lock can block reads needed by publication

VcOperation holds the write lock through commitChanges. A backend can publish a change within that call;
a publisher waiting for another thread to open the resource prevents that reader from acquiring the lock.

**Sources.** [VcResource.java](src/main/java/pro/deta/orion/util/VcResource.java),
[LocalBlobStorage.java](src/main/java/pro/deta/orion/storage/LocalBlobStorage.java),
[configuration event consumer](../configuration/src/main/java/pro/deta/orion/config/BlobOrionConfigurationStorage.java#L103),
[GitBlobStorageTest.java](../bootstrap/src/test/java/pro/deta/orion/GitBlobStorageTest.java#L302),
[22_vc-event-publication.md](../../docs/plans/tasks/22_vc-event-publication.md).

**Contract and evidence.** Task 22 requires a committed revision to be readable during publication. The
existing disabled Git-backed test describes that interleaving. The commit and its conflict checks must
remain serialized.

**Minimal repair and alternatives.** Separate mutation from notification at the shared commit boundary,
retaining notification order and delivery only for successful writes. Moving locking to individual
backends risks diverging conflict semantics. Re-enable the existing test and cover failed commits.

**Priority and confidence.** High impact from a stalled commit and readers. Medium-to-high repair effort
across backend notification contracts. High confidence from the lock scope and documented test; no timing
experiment was run.
