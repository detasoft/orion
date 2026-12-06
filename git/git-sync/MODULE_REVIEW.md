# Git synchronization review

## 4. A directory sync failure leaves the live queue behind the replaced state file

**Problem.** The state file is atomically replaced before the directory is forced.
If forcing the directory fails, the store throws and retains its previous snapshot
in memory. A new store can read the replacement while the existing store still
reports the older queue and can overwrite the replacement on its next update.

**Sources.** [`FileGitSyncStateStore.updateSnapshot` and `writeFile`](src/main/java/pro/deta/orion/git/sync/FileGitSyncStateStore.java)
establish that order. [`GitSyncStateStore`](src/main/java/pro/deta/orion/git/sync/GitSyncStateStore.java)
uses it for enqueue, claim, completion, and retry. [The file store tests](src/test/java/pro/deta/orion/git/sync/FileGitSyncStateStoreTest.java)
cover restart and successful directory forcing. The server coordinator is still
pending in the [primary-upstream plan](../../docs/plans/tasks/07_external-git-repository-sync/01_primary-upstream.md).

**Documented behavior and contract.** The [plan](../../docs/plans/tasks/07_external-git-repository-sync/01_primary-upstream.md#outbound-synchronization)
requires durable coalesced work that survives restart. A failed directory sync leaves
crash durability uncertain even though the new file is already visible. The live
store must account for the visible replacement before accepting more mutations.

**Minimal repair.** Distinguish failures before replacement from failures during
directory sync. Reconcile the live snapshot with the visible state before further
operations and continue reporting the durability failure to the original caller.
Exercise the existing directory-sync seam with a failure after replacement, then
compare the live state and the reopened state before an unrelated update.

**Alternatives and consequences.** Disabling the store after a failed directory sync
also prevents stale writes, but requires reopening it before further work. Reporting
success after replacement alone would weaken the durability guarantee.

**Confidence.** High for the divergence at the store boundary. The chance of a
directory sync failure depends on filesystem support and operational failures.

**Priority signals.** Moderate importance for the durable queue API and limited
immediate server impact because the coordinator is pending. Moderate repair effort
because failure handling must preserve lease semantics and restart recovery.
