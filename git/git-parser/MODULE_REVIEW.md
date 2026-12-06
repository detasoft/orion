# Git parser review

## 17. Receive-pack publishes index entries before retaining their pack bytes

**Problem.** Receive-pack publishes the pack index before completing its storage access.
If the index publication takes effect but returns an I/O failure, the command takes
the unpack-failure path and the repository context can discard the pack bytes.
An index then points to a pack that no longer exists. Successful pushes also invoke
index publication again after completing storage.

**Sources.** [`PushCommand.receivePack`](src/main/java/pro/deta/orion/git/parser/v2/command/PushCommand.java)
publishes during ingestion. [`GitRepositoryContext.publish` and `close`](src/main/java/pro/deta/orion/git/parser/v2/GitRepositoryContext.java)
apply storage and publish again on success, or discard unfinished storage on close.
[The production native context](../../net/git-transport/src/main/java/pro/deta/orion/transport/git/NativeGitRepositoryContext.java)
also publishes again before processing ref changes. The
[S3 index](../git-s3-storage/src/main/java/pro/deta/orion/git/s3/S3GitIndexApi.java)
writes the manifest before returning success. If the manifest write succeeds remotely
but its acknowledgement is lost, [S3 storage discard](../git-s3-storage/src/main/java/pro/deta/orion/git/s3/S3GitStorage.java)
can still remove the pack. [The push tests](src/test/java/pro/deta/orion/git/parser/v2/command/PushCommandTest.java)
exercise successful pushes and ingestion failures before publication.

**Documented behavior and contract.** [`GitStorageAccess`](src/main/java/pro/deta/orion/git/parser/v2/storage/GitStorageAccess.java)
requires finishing storage before publishing the index. Ref changes still depend on
the retained pack and published index.

**Minimal repair.** Finish storage and publish the index once while the original pack
access is live. Then validate and publish refs using fresh read access. Preserve
storage-failure reporting and add coverage for an index write whose acknowledgement
fails after the write takes effect.

**Alternatives and consequences.** Keeping publication in the later ref phase requires
carrying the ingest access across phases. Retrying publication alone cannot prevent
discard after a failure with an uncertain outcome.

**Confidence.** High for the ordering and duplicate call. The S3 failure outcome is
inferred from the write and cleanup paths.

**Priority signals.** High importance because the index can retain entries for deleted
pack bytes. Moderate repair effort because the ordering spans the generic and native
receive-pack contexts.
