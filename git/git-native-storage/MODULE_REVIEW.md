# Native Git storage review

## 9. File metadata can name a different repository than its storage directory

**Problem.** If a restore puts metadata under a different repository's hashed directory,
the file backend accepts its canonical name. Listing can return a name that cannot open
that directory, while lookup by the directory's name returns a differently named repository.

**Sources.** [`FileNativeGitRepositoryFactory`](src/main/java/pro/deta/orion/git/nativestorage/FileNativeGitRepositoryFactory.java)
selects the directory from the requested name and reads identity from metadata. The
[`NativeGitRepositoryProvider`](src/main/java/pro/deta/orion/git/nativestorage/NativeGitRepositoryProvider.java)
retains the resulting handle under the requested name.
[`FileNativeGitRepositoryProviderTest`](src/test/java/pro/deta/orion/git/nativestorage/FileNativeGitRepositoryProviderTest.java)
covers canonical lookup and noncanonical metadata spelling.

**Documented behavior and contract.** No separate prose contract was found. The provider tests
establish that lookup and persistent identity agree. The
[S3 backend](../git-s3-storage/src/main/java/pro/deta/orion/git/s3/S3NativeGitRepositoryFactory.java)
already checks the analogous metadata-to-storage-key invariant.

**Minimal repair.** Verify that the canonical metadata name maps to the containing directory
at the shared metadata reader. Check that opening and listing reject a misplaced repository
while an ordinary reopen still works.

**Alternatives and consequences.** Checking only on open leaves listing inconsistent.
Using only the requested name hides the stored identity mismatch.

**Confidence.** High for the file backend. The scenario requires misplaced or corrupted
persisted metadata.

**Priority signals.** Moderate importance because repository identity becomes inconsistent
during recovery. Easy repair using the existing name-to-directory mapping.
