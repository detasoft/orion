# Third-Party Notices

Orion source code is licensed as described in `LICENSE`. Third-party
dependencies remain under their own licenses.

The build places upstream copies of Maven dependency notices under
`META-INF/orion/licenses/maven/` in the application JAR. Vite writes
licenses for the bundled user interface to
`META-INF/orion/frontend/THIRD_PARTY_LICENSES.md`.

The distribution build also collects the upstream license and notice files
from the Session Host Cargo lockfile under `META-INF/orion/licenses/rust/`.
This includes license files for code vendored by those crates, as well as
licenses for build-time and platform-specific dependencies in the lockfile.

H2 MVStore declares the Mozilla Public License 2.0 and Eclipse Public License
1.0. The archive includes the upstream dual-license text and corresponding
source location under `licenses/h2-mvstore-<version>/`. The bundled Java
runtime carries its license notices under `runtime/legal/`.
