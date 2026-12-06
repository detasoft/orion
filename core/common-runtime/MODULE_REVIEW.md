# Module review: core/common-runtime

## 2. Local and in-memory blob publication can block reads of committed revisions

`LocalBlobStorage` and `InMemoryBlobStorage` publish change events inside the write lock held
by `VcOperation.commit`. If publication waits for another thread to open a snapshot of the
same resource, that thread must wait for the lock the committing thread still holds.

**Sources.** [VcResource.java](src/main/java/pro/deta/orion/util/VcResource.java),
[LocalBlobStorage.java](src/main/java/pro/deta/orion/storage/LocalBlobStorage.java),
[InMemoryBlobStorage.java](src/main/java/pro/deta/orion/storage/InMemoryBlobStorage.java),
[BlobStorageTest.java](src/test/java/pro/deta/orion/storage/BlobStorageTest.java).

**Contract and evidence.** Snapshot acquisition, commit serialization and conflict checks
must remain safe. The existing blob tests cover successful publication and conflict handling.
The blocking publication scenario has not been reproduced for these backends.

**Minimal repair and alternatives.** Publish a successful change after releasing the
snapshot lock while retaining notification order. Allowing unlocked reads would require
independently establishing snapshot consistency for each backend.

**Priority and confidence.** High impact if publication waits for a reader. High confidence
in the lock dependency and unverified frequency in production.
