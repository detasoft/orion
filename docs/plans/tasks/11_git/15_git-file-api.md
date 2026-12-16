# Git file operations through entries and refs

- Owner: codex, session 01a1bf5a-d968-7453-bbc8-bf18e2e7024a, branch `codex/git-file-api`,
  worktree `.worktrees/git-file-api`, started 2026-12-16 23:37 Europe/Amsterdam.

## Requirements and dependencies

Give native and proxy repositories one file API. Use existing storage, revision and provider contracts.
This change is independent of wire, client and delta work. Keep commit creation separate from publication.

## Design and implementation

1. Reject duplicate raw names and invalid tree segments, preserve executable modes, distinguish file
   and symlink conflicts, and remove redundant object copies and ID conversions.
2. Resolve paths, listings and edits consistently within GitFileAccess. Cache immutable trees by ID for
   one operation. Keep distinct raw names, including non-UTF-8 names. Preview IDs without writing trees.
3. Expose live GitEntry addresses with navigation, metadata, reading, listing, writing and deletion.
   Protect the root. Migrate every path consumer and remove obsolete public paths.
4. Bind GitRef to a repository and full ref name. Provide head, open, openOrCreate, read, update and
   createAt. Validate expected ref names and revisions. Keep direct hash access and low-level ref
   transport. Migrate all callers including test support and remove replaced entry points.
5. Verify tree reads, proxy refresh and push counts, lifecycle, mode and conflict handling.

## Acceptance

Compile production and test consumers. Exercise raw names, malformed trees, staged and stored entries,
immutable cache isolation, one commit per operation, absent refs, direct commit requirements, stale
publication and proxy behavior. Verify adapter interoperability and report actual checks and limitations.
