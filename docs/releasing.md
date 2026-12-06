# Build and publish an Orion release

Run build and publication commands from the repository root.

## Distribution

Build runnable bootstrap artifacts with the `dev` profile:

```sh
./mvnw package -Pdev -pl core/bootstrap -am
```

The build attaches two single-file jars:

- `core/bootstrap/target/bootstrap-0.1.0-all.jar` - a regular shaded
  `java -jar` artifact.
- `core/bootstrap/target/bootstrap-0.1.0-executable.jar` - the same
  application with Orion's POSIX/LSB launcher prepended for direct execution
  and init.d service installation.

The executable jar also gets a convenience checksum:

- `core/bootstrap/target/bootstrap-0.1.0-executable.jar.sha256`

Build the self-contained `jlink` distribution with the optional `dist` profile:

```sh
./mvnw package -Pdev,dist -pl core/bootstrap -am
```

The distribution build writes an unpacked image and an archive:

- `core/bootstrap/target/orion-dist/` - an unpacked Orion installation with
  `bin/orion`, `lib/orion.jar`, and a bundled Java runtime under `runtime/`.
- `core/bootstrap/target/orion-dist.tar.gz` - the same installation packaged as
  a tar archive.

Run the regular artifact directly:

```sh
java -jar core/bootstrap/target/bootstrap-0.1.0-all.jar
```

Run the executable artifact from the command line:

```sh
core/bootstrap/target/bootstrap-0.1.0-executable.jar run
core/bootstrap/target/bootstrap-0.1.0-executable.jar start
core/bootstrap/target/bootstrap-0.1.0-executable.jar status
core/bootstrap/target/bootstrap-0.1.0-executable.jar stop
core/bootstrap/target/bootstrap-0.1.0-executable.jar restart
```

The launcher keeps the LSB metadata required by init.d, then passes the command
line to the JVM. Service commands such as `start`, `stop`, `status`, and
`restart` are handled by Orion's Java entry point.

For a Linux service-style installation, copy the executable artifact to the
target host and register it under `/etc/init.d`:

```sh
sudo install -d /opt/orion
sudo install -m 755 core/bootstrap/target/bootstrap-0.1.0-executable.jar \
  /opt/orion/orion.jar
sudo ln -s /opt/orion/orion.jar /etc/init.d/orion
sudo service orion start
```

## Publishing

1. Prepare a row for the exact version in the [release manifest](../RELEASES.md).
   Keep it marked unreleased until first public distribution. At publication,
   record the UTC calendar date and its fourth anniversary as the change date,
   consistent with the [project license](../LICENSE).
2. Review the materials shipped in the archive, including third-party source,
   generated code and binaries. Update the [third-party notices](../THIRD_PARTY_NOTICES.md)
   with each component's name, version, source, license text and required notices.
   Check the application JAR includes the Orion license, both canonical license
   texts, notices, trademark policy, release manifest and release notes.
3. Run the release checks and prepare the dependency license report or SBOM
   for the exact build. Attach it to the release.

The publication goals skip tests. Run the appropriate goal for the destination:

```sh
make publish-github VERSION=0.1.0 RELEASE_NOTES=RELEASE_NOTES.md GPG_KEY="$GPG_KEY"
make publish-central VERSION=0.1.0
```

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
Maven dependencies; it does not inventory npm packages or Rust crates.
Stable versions also require `GPG_KEY=<fingerprint>` and upload a detached
archive signature. The selected signing key must be available to GPG.

For Central, register the `pro.deta` namespace, enable snapshots for it, and
generate a Central Portal user token. Export its two values as
`SONATYPE_USERNAME` and `SONATYPE_PASSWORD`, and configure Maven's
`~/.m2/settings.xml` with this server entry:

```xml
<server>
  <id>central</id>
  <username>${env.SONATYPE_USERNAME}</username>
  <password>${env.SONATYPE_PASSWORD}</password>
</server>
```

`publish-central` builds bootstrap and its reactor dependencies, including
the parent BOM, with sources and Javadoc artifacts. The bootstrap SBOM is
attached as a Maven artifact. This goal uses an installed Maven 3 through
`CENTRAL_MAVEN` (default: `mvn`, version 3.9.2 or newer), because the Sonatype plugin currently does
not support Maven 4. Override it with `CENTRAL_MAVEN=/path/to/maven-3/bin/mvn`
when `mvn` selects another installation. Ordinary builds and GitHub publishing
continue to use `MAVEN` (default: `./mvnw`). Snapshot versions go to
`https://central.sonatype.com/repository/maven-snapshots/` without GPG signing.
Stable versions are signed with Maven GPG Plugin and published automatically
through Central Portal after validation; the command waits for publication.
This goal bypasses the Maven build cache so POM preparation, signing and
publishing execute on every invocation. It does not delete the cache or affect
ordinary builds and server startup.
Use `GPG_KEY=<fingerprint>` to select a signing key.
Token values and signing passphrases must stay outside the repository.

The standalone Rust Maven Plugin has its own publishing configuration and is
not published by either goal.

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
