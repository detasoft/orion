# Orion 0.1.0 developer preview

Status: unreleased candidate.

## GitHub proxy

The first-user workflow is to access a private GitHub repository through Orion.
Git clients connect to Orion over SSH. Orion connects to GitHub over authenticated
HTTPS. The preview scope includes cloning and fetching a configured branch,
pushing with a write grant, and denying pushes from a read-only identity.

The Linux ARM64 smoke test for this workflow also checked that a direct upstream
change reached the client and that the pinned SSH host key and read access
survived a restart. Recovery coverage is limited to restoring a complete,
quiesced local generation using the same Orion version. The supported setup is a single server with local storage.

Outside this preview are S3-backed Git, background GitHub mirroring, client
access over HTTP(S) or the native Git protocol, agent/session orchestration,
shared workspaces, enterprise SSO, high availability, production SLAs,
multiplatform certification, live rollback and in-place upgrades or downgrades.

Publication is pending final security and dependency review of the distribution.
