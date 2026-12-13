# Development environment

Run the commands below from the repository root on macOS or Linux.

## Processes and ownership

| Process | Start | Purpose |
| --- | --- | --- |
| Orion server | `make run-server` | Backend, packaged UI, HTTP on `8000`, SSH on `8022` by default |
| AgentD | `make run-agent` | Starts Orion if needed and connects using an enrolled admin key |
| Vite | `make run-vite` | UI development on `4173`, with hot updates and `/api` proxied to `8000` |
| Server + Vite | `make run-dev` | Start both with one command |

The Make goals start the development services in the background. Use
`make stop` to shut them down. Gradle builds the development runtime before
launching it and skips tests.
For UI development, open the Vite `Local` URL from `vite.log`.
Set `VITE_PORT` to request a different Vite port, for example `make run-dev VITE_PORT=5173`.
`ORION_BIND_ADDRESS` and `VITE_HOST` default to `127.0.0.1` for the Gradle dev stack.
`ORION_HTTP_PORT`, `ORION_SSH_PORT`, and `ORION_GIT_PORT` set the Orion listeners
and override values loaded with `--config`. Gradle uses those same settings for
the Vite proxy and AgentD connection. `VITE_PORT` sets the UI listener.
The `orionDev` block in `build.gradle` defines the launch commands and ports.
Gradle checks the listening addresses before launching Orion or Vite and
reports a bind conflict with the service name, address, and port.

## Prerequisites

- JDK 21 or newer compatible with the project, Git, OpenSSH, and Make.
- Checkout builds use `./mvnw`, which downloads the pinned Maven Daemon (mvnd)
  on first use. Publishing to [Maven Central](docs/releasing.md#publishing)
  requires a separate Maven 3 installation (3.9.2 or newer).
- Node.js and npm on `PATH`. The Maven frontend build pins Node.js `22.22.2`;
  use the same version for local UI development.
- Rust toolchain `1.97.0` for the native session host. `make rust-install`
  installs the pinned toolchain, installing rustup first if necessary.
- A desktop browser. Automatic opening uses `open` on macOS and `xdg-open` on
  Linux; `BROWSER=none` disables opening during `make run-dev`.

Python remains a tool for optional maintenance scripts; it is
not required to start the server, agent, Vite, or Maven tests. Docker is needed
for the external integration-test fixture, not for the basic local environment.

Maven ignores repositories declared by dependencies. Downloads use Maven Central and
repositories explicitly configured by the project or Maven settings, so dependency POMs
cannot add download hosts such as Shibboleth. This policy is set in `.mvn/maven.config`.

Install frontend dependencies once and after the lockfile changes:

```sh
npm --prefix net/frontend/ui ci
```

If a clean Maven installation cannot resolve the repository's Rust Maven plugin,
install its tagged version locally:

```sh
make rust-maven-plugin-install
```

## First start

Set the password for the protected key-material store in each server terminal:

```sh
export ORION_KEY_MATERIAL_PASSWORD='choose-a-local-development-password'
make init-server
```

`init-server` starts the server with `--create-if-missing`. Use it to initialize a
new installation, not to replace missing keys in an existing installation. Keep
the password for subsequent starts and follow the
[key-material backup guide](docs/key-material-backup-and-restore.md).

Gradle prints the paths to the owner-only `server.log` and `server.err.log` files.
The generated `---ROOT PASSWORD: ...` line goes to `server.log`.
Use `tail -f ~/.local/state/orion/dev/server{,.err}.log` to follow both streams
with the default state directory.

`--root-pass-file <path>` keeps the password out of that shared log. The server writes the
generated password to the given owner-only file and prints `---ROOT PASSWORD FILE: <path>`
instead of the password. It replaces an existing file at that path and requires a POSIX
filesystem.

```sh
make init-server ORION_ARGS='--root-pass-file /tmp/orion-root.pass'
```

While the server is running, enroll the admin SSH key from another terminal:

```sh
make enroll-admin-key
```

The command uses the SSH client's key configuration and prompts for the initial
Orion root password. Enrollment is needed for the local agent launcher and for
automatic development UI login. Stop the initial server with Ctrl-C before
switching to `make run-dev`.

## Daily development

```sh
export ORION_KEY_MATERIAL_PASSWORD='your-existing-store-password'
make run-dev
# After enrolling the admin key, start all three services in one command:
make run-dev SERVICES="server vite agent"
```

To connect an agent, follow the [AgentD checkout guide](agent/agentd/README.md#run-from-the-checkout).
Use `SERVICES` with `make run-dev` to choose any combination of `server`,
`vite`, and `agent`. By default it starts `server` and `vite`.

Vite opens a browser with an authenticated development session under `make run-dev`.
The opener waits up to two minutes for Orion and obtains a token through the
enrolled SSH key. For an already running Vite instance:

```sh
make open-ui
# If you started Vite with VITE_PORT=5173:
make open-ui URL=http://localhost:5173
```

Starting Vite directly with npm does not request automatic Orion login; use
`make open-ui` when needed. The Make goals request the configured Vite port
with `--strictPort`.

`ORION_ARGS` supplies server arguments, for example:

```sh
make run-server ORION_ARGS=--reset-root-pass
```

`make run-session COMMAND=/bin/sh` is a separate local terminal-session
diagnostic. It builds the Rust session host and runs AgentD's `terminal start`
command; it is not the connected agent started by `make run-agent`.

## Status, stopping, and PID records

```sh
make status
make status SERVICE=server
make stop SERVICE=agent
make stop
make restart SERVICE=vite
make dev-help
```

`SERVICE` accepts `server`, `agent`, or `vite`. Omit it to inspect or stop all
three. `make restart` without `SERVICE` restarts the server and Vite.
Gradle writes one PID file and redirects output into two append-only log files per service in
`${XDG_STATE_HOME:-$HOME/.local/state}/orion/dev`. Set `ORION_DEV_DIR` consistently
across start, status, and stop to run an independent stack with different ports.
`status` checks the saved PID and the configured listening address and ports. To follow the Vite log
with the default path, run `tail -f ~/.local/state/orion/dev/vite{,.err}.log`.

The packaged distribution's `start/stop/status` commands have their own existing
service-manager PID file. AgentD's `agentd.lock` protects its state directory.

## Files and configuration

| Location | Contents |
| --- | --- |
| `orion_root/` | Default local server state, including protected key material |
| `orion_root/agentd-local/` | Default connected AgentD state and its process lock |
| `orion_root/logs/` | Default scoped server logs |
| `${XDG_STATE_HOME:-$HOME/.local/state}/orion/dev/` | Development PID files and service logs |
| Module `target/` directories | Maven and native build outputs |
| `net/frontend/ui/node_modules/` | UI development dependencies |

Keep runtime data and secrets out of Git. See the [administration guide](docs/administration.md#configuration) for
server configuration and [frontend guide](net/frontend/ui/README.md) for UI details.

## Tests

```sh
make test
make test MODULE=tests/test-support TEST=SessionHostLinuxMakefileTest
make test MODULE=core/bootstrap TEST='AppTest#*' LOG=/tmp/orion-focused.log
make session-host-test
npm --prefix net/frontend/ui test
```

`MODULE` and `TEST` must be supplied together. `LOG` is optional for full and
focused Maven tests. Make uses `package -Pdev -T 4 -q`, includes reactor
dependencies for focused tests, and uses ordinary system temporary storage.

Java test stdout and stderr go to a separate file for each test class in its module:
`target/surefire-reports/<test-class>-output.txt` for unit tests and
`target/failsafe-reports/<test-class>-output.txt` for integration tests.
This also applies to direct Maven invocations without `-Pdev`. Test summaries and
failure reports remain in the Maven console; `LOG` separately captures Maven's build output.

Build caching can reuse successful results. To bypass it:

```sh
make test MAVEN='./mvnw -Dmaven.build.cache.enabled=false'
```

For integration services and browser tests, follow
[tests/README.md](tests/README.md) and the
[external-services guide](tests/external-services/README.md). `make help` lists
all supported goals. `make browser-test URL=http://localhost:8000 OBSERVE=1`
opens the fixture's noVNC view and tests an already running Orion instance.

### Build and test diagnostics

Use `./mvnw --version` to inspect the toolchain and `./mvnw --stop` to stop its daemons.

Unit tests use normal log levels by default. Enable project DEBUG logging for a
local test run with:

```sh
./mvnw package -Pdev -Dorion.test.debug=true
```

Tune the test log level and categories when needed:

```sh
./mvnw package -Pdev \
  -Dorion.test.debug=true \
  -Dorion.test.log.level=TRACE \
  -Dorion.test.log.categories=pro.deta.orion.git,org.eclipse.jgit=WARN
```

Run all tests with Java Flight Recorder analytics:

```sh
make test-jfr
```

Open `target/test-analytics/<run-id>/index.html` for allocation reports, recordings,
and flame graphs.
