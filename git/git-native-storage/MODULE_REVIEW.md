# Native Git storage review

## 8. Saving one file can rename or drop untouched imported tree entries

**Problem.** Saving a regular file in a directory with imported non-UTF-8 names rewrites
those names using replacement characters. Distinct names can also collapse to the same
map key, dropping an untouched entry even though the file save succeeds.

**Sources.** [The shared tree reader](src/main/java/pro/deta/orion/git/fileapi/GitFileApiSupport.java)
decodes the name as UTF-8. [`GitFileAccess`](src/main/java/pro/deta/orion/git/fileapi/GitFileAccess.java)
keys entries by the decoded name and re-encodes them when rebuilding a directory.
[The bootstrap fetcher](../git-runtime/src/main/java/pro/deta/orion/git/proxy/NativeBootstrapGitFetcher.java)
imports upstream objects. [`GitFile`](src/main/java/pro/deta/orion/git/fileapi/GitFile.java)
commits edits through this file API.

**Documented behavior and contract.** No UTF-8-only restriction was found for imported trees.
[`NativeGitFileModesTest`](src/test/java/pro/deta/orion/git/nativestorage/NativeGitFileModesTest.java)
already checks that unrelated imported entries survive a save, using valid Unicode names.
Untouched tree names, modes, and object IDs must survive edits.

**Minimal repair.** Carry original name bytes through the existing tree-entry representation
and use those bytes for identity, order, and serialization. Encode string API paths at
lookup. Verify preservation after edits in the root and a nested directory.

**Alternatives and consequences.** Rejecting an unrepresentable imported name before publication
would prevent silent loss with a smaller change, but would prevent file edits in those trees.

**Confidence.** High for the static loss path. No affected deployed repository was identified.

**Priority signals.** High importance because a successful edit can silently change unrelated
files. Moderate repair effort, localized to tree handling with observable round-trip coverage.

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
