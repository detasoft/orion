# Module review: core/bootstrap-configuration

## 1. Partial SSH and HTTP configuration changes their default ports

Adding a section with only hostKeys or address creates a new child configuration. Its no-argument
constructor inherits port 9418. Omitting the whole section instead gives SSH 8022 and HTTP 8000.

**Sources.** [BootstrapConfiguration.java](src/main/java/pro/deta/orion/bootstrap/config/BootstrapConfiguration.java#L36),
[TransportConfig.java](src/main/java/pro/deta/orion/bootstrap/config/TransportConfig.java#L12),
[SshTransportConfig.java](src/main/java/pro/deta/orion/bootstrap/config/SshTransportConfig.java),
[HttpTransportConfig.java](src/main/java/pro/deta/orion/bootstrap/config/HttpTransportConfig.java),
[BootstrapConfigurationReaderTest.java](src/test/java/pro/deta/orion/bootstrap/config/location/BootstrapConfigurationReaderTest.java),
[GitSshTransportService.java](../../net/git-transport/src/main/java/pro/deta/orion/transport/git/GitSshTransportService.java#L77),
[administration.md](../../docs/administration.md).

**Contract and evidence.** The documented SSH host-key example omits the port. Both listeners should keep
their protocol default unless a port is configured. Current tests with explicit ports cannot detect this
difference.

**Minimal repair and alternatives.** Make the protocol-specific constructors own the defaults and use
them for omitted sections too. Test omitted ports and explicit overrides for partial YAML and TOML
configurations. Requiring every example to specify a port leaves the two parsing paths inconsistent.

**Priority and confidence.** High operational importance because a listener moves or conflicts at
startup. Small local repair. High confidence in the constructor and binding paths; verify each
configuration format.
