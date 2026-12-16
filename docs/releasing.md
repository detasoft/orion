# Build and publish an Orion release

Run build and publication commands from the repository root.

## Distribution

Build the runnable bootstrap artifacts with Gradle:

```sh
./gradlew :core:bootstrap:executableJar
```

The build attaches two single-file jars:

- `gradle/build/bootstrap/libs/bootstrap-0.1.0-all.jar` - a regular shaded
  `java -jar` artifact.
- `gradle/build/bootstrap/libs/bootstrap-0.1.0-executable.jar` - the same
  application with Orion's POSIX/LSB launcher prepended for direct execution
  and init.d service installation.

The executable jar also gets a convenience checksum:

- `gradle/build/bootstrap/libs/bootstrap-0.1.0-executable.jar.sha256`

Build the self-contained `jlink` distribution with Eclipse Temurin 21:

```sh
make dist
```

The distribution build writes an unpacked image and an archive:

- `gradle/build/bootstrap/orion-dist/` - an unpacked Orion installation with
  `bin/orion`, `lib/orion.jar`, and a bundled Java runtime under `runtime/`.
- `gradle/build/bootstrap/orion-dist.tar.gz` - the same installation packaged as
  a tar archive.

Run the regular artifact directly:

```sh
java -jar gradle/build/bootstrap/libs/bootstrap-0.1.0-all.jar
```

The executable JAR accepts `run`, `start`, `status`, `stop`, and `restart`, for example:

```sh
gradle/build/bootstrap/libs/bootstrap-0.1.0-executable.jar run
```

For a Linux service-style installation, copy the executable artifact to the
target host and register it under `/etc/init.d`:

```sh
sudo install -d /opt/orion
sudo install -m 755 gradle/build/bootstrap/libs/bootstrap-0.1.0-executable.jar \
  /opt/orion/orion.jar
sudo ln -s /opt/orion/orion.jar /etc/init.d/orion
sudo service orion start
```

## Publishing

1. Prepare a row for the exact version in the [release manifest](../RELEASES.md).
   Keep it marked unreleased until first public distribution. At publication,
   record the UTC calendar date and its fourth anniversary as the change date,
   consistent with the [project license](../LICENSE).
2. Check the [third-party notices](../THIRD_PARTY_NOTICES.md) against the archive
   contents. Review components that ship without license files or bundle their
   own dependencies. Check the application JAR includes the Orion license, both
   canonical license texts, notices, trademark policy, release manifest and
   release notes.
3. Run the release checks and prepare the dependency license report or SBOM
   for the exact build. Attach it to the release.

The publication goal builds the release artifacts. Run the tests separately before publishing:

```sh
make publish-github VERSION=0.1.0 RELEASE_NOTES=RELEASE_NOTES.md GPG_KEY="$GPG_KEY"
```

Publication requires an explicit `VERSION` on every invocation. When running
`./gradlew :core:bootstrap:publishGithub` directly, pass `-Prevision=0.1.0` with the
release version and supply `RELEASE_NOTES`, `GPG_KEY` and any `GITHUB_REPO` override
as environment variables. The normal build's default version does not apply.

For GitHub, authenticate with `gh auth login`, check out a clean, committed
version, and push its `v<VERSION>` tag to `detasoft/orion` first. `RELEASE_NOTES`
must name a file containing the approved public release text. The goal creates
a GitHub Release using that text and the title `Orion <VERSION>`. A version ending
in `-SNAPSHOT` creates a prerelease.
An existing release receives additional platform assets without replacing
existing files or changing its notes. Override `GITHUB_REPO` for another repository.

The uploaded archive is named `orion-<VERSION>-<os>-<arch>.tar.gz`. It contains
the existing host-specific `jlink` distribution, including its embedded legal
notices. A SHA-256 checksum and CycloneDX JSON SBOM accompany it. This is a
build for the current host, not a cross-platform build. The SBOM describes
the JVM runtime dependency graph. It excludes npm packages and Rust crates.
Stable versions also require `GPG_KEY=<fingerprint>` and upload a detached
archive signature. The selected signing key must be available to GPG.

## Release Verification

For a stable GitHub release, download the archive, checksum and detached
signature for the same platform. Check the SHA-256 using the
[archive installation instructions](quick-start.md#1-install-the-archive).
From the download directory, verify the signature and check the fingerprint
against the expected release key:

```sh
asset=orion-0.1.0-darwin-arm64.tar.gz
gpg --verify "$asset.asc" "$asset"
```

For a signed standalone JAR, verify its own detached signature:

```sh
gpg --verify orion.jar.asc orion.jar
```

The self-executable jar also exposes a convenience verifier. It still delegates
cryptographic verification to `gpg`, but handles argument parsing, key download,
fingerprint checks, and temporary keyring setup in Java:

```sh
./orion.jar verify --fingerprint "<release-key-fingerprint>"
```

By default, the verifier downloads the release public key from
`https://www.deta-it.com/.well-known/orion/release.asc` and reads a sibling
signature file named `<orion.jar>.asc`. Use these options or matching
environment variables to override the defaults:

- `--key PATH` or `ORION_RELEASE_PUBLIC_KEY`
- `--key-url URL` or `ORION_RELEASE_PUBLIC_KEY_URL`
- `--fingerprint VALUE` or `ORION_RELEASE_KEY_FINGERPRINT`
- `--signature PATH` or `ORION_RELEASE_SIGNATURE`
- `--signature-url URL` or `ORION_RELEASE_SIGNATURE_URL`
- `--artifact PATH`
- `--gpg PATH` or `ORION_GPG`

The command fails closed when no expected release key fingerprint is supplied.
