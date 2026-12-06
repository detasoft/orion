# Module review: core/command

## 8. Completing an action after an explicit path uses the current node

From the root, typing `/repository l` and requesting completion can omit `ls`. The navigator resolves the
repository path, then discards it because the action being completed is not yet a full token.

**Sources.** [CommandNavigator.java](src/main/java/pro/deta/orion/command/CommandNavigator.java#L80),
[ReadOnlyDomainCommandCatalog.java](../../net/git-transport/src/main/java/pro/deta/orion/transport/git/command/ReadOnlyDomainCommandCatalog.java),
[CommandNavigatorTest.java](src/test/java/pro/deta/orion/command/CommandNavigatorTest.java),
[administration.md](../../docs/administration.md).

**Contract and evidence.** The SSH command catalog accepts an action after a path. Completion should use
the visible actions at that path and retain its ordinary visibility checks. No independent completion
syntax for this case is documented.

**Minimal repair and alternatives.** Handle the action-position case using the already resolved location,
and test absolute and relative paths. Requiring a prior directory change would make completion and
execution accept different navigation forms.

**Priority and confidence.** Medium usability impact, small local repair. High confidence in the control
flow; no interactive terminal run.
