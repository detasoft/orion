# Orion

Orion is a self-hosted Git server written in Java. It controls access to
repositories and branches through SSH identities, roles, and grants.

The 0.1.0 developer preview is an unreleased candidate for a single server
with local storage. Its first-user workflow connects Git clients to Orion over
SSH and Orion to a private GitHub repository over authenticated HTTPS. Writers
can push to a configured branch and readers can clone and fetch it.
[Preview scope and limitations](RELEASE_NOTES.md)

## Get started

- **Install from an archive.** Follow the [Quick Start](docs/quick-start.md)
  to initialize Orion, enroll an SSH key, and clone, push, and fetch through
  the GitHub proxy.
- **Run from source.** Follow the [development guide](DEVELOPMENT.md) for
  prerequisites, first startup, local UI development, and tests.
- **Configure a running server.** Use the [administration guide](docs/administration.md)
  for ACLs, Git proxies, the admin API, OIDC, and HTTPS. For recovery, see
  [key-material backup and restore](docs/key-material-backup-and-restore.md).

## Project

- [Build, publish, and verify a release](docs/releasing.md)
- [Contribute to Orion](CONTRIBUTING.md)

## License

Orion is source-available under the Business Source License 1.1. Each version
changes to AGPL-3.0-or-later four years after its first public distribution.
See the [license and additional use grant](LICENSE), [release manifest](RELEASES.md),
[notices](NOTICE.md), and [trademark policy](TRADEMARKS.md).
