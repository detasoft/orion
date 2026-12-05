package pro.deta.orion.provisioning;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.agent.protocol.AgentGeneration;
import pro.deta.orion.agent.protocol.AgentLaunchId;
import pro.deta.orion.agentd.runtime.BundledSessionHost;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledOnOs(OS.LINUX)
class RemoteAgentdProcessControlShellTest {
    private static final AgentLaunchId LAUNCH = new AgentLaunchId(
            UUID.fromString("10010203-0405-0607-0809-0a0b0c0d0e0f"));

    @Test
    void aProcessThatKeepsTheFileOpenWithoutItsLockCannotBeAdopted(@TempDir Path root) throws Exception {
        try (Fixture fixture = fixture(root)) {
            fixture.control.proveUnpublishedIdentity(fixture.identity);
            assertThat(fixture.control.inspect(fixture.identity))
                    .isEqualTo(RemoteAgentdProcessControl.ProcessState.MATCHING);
            fixture.owner.getOutputStream().write('\n');
            fixture.owner.getOutputStream().flush();
            assertThat(fixture.output.readLine()).isEqualTo("unlocked");

            assertThatThrownBy(() -> fixture.control.proveUnpublishedIdentity(fixture.identity))
                    .isInstanceOf(ProvisioningException.class)
                    .satisfies(error -> assertThat(((ProvisioningException) error).failure())
                            .isEqualTo(ProvisioningFailure.UNCERTAIN_IDENTITY));
        }
    }

    @Test
    void requiresExactMetadataAndOwnerOnlyPermissions(@TempDir Path root) throws Exception {
        try (Fixture fixture = fixture(root)) {
            Files.writeString(fixture.record, AgentdProcessRecord.serialize(fixture.identity) + "extra\n");
            assertFailure(fixture, ProvisioningFailure.UNCERTAIN_IDENTITY);
            Files.writeString(fixture.record, "x".repeat(AgentdProcessRecord.MAX_BYTES + 1));
            assertFailure(fixture, ProvisioningFailure.UNSAFE_IDENTITY);
            Files.writeString(fixture.record, AgentdProcessRecord.serialize(fixture.identity));
            Files.setPosixFilePermissions(fixture.record, PosixFilePermissions.fromString("rw-r-----"));
            assertFailure(fixture, ProvisioningFailure.UNSAFE_IDENTITY);
            Files.delete(fixture.record);
            Files.createSymbolicLink(fixture.record, root.resolve("missing"));
            assertFailure(fixture, ProvisioningFailure.UNSAFE_IDENTITY);
            Files.move(fixture.lock.getParent(), root.resolve("moved"));
            Files.createSymbolicLink(fixture.lock.getParent(), root.resolve("moved"));
            assertFailure(fixture, ProvisioningFailure.UNSAFE_IDENTITY);
        }
    }

    @Test
    void rejectsADifferentLaunchIdForTheSamePidBeforeSignalling(@TempDir Path root) throws Exception {
        try (Fixture fixture = fixture(root)) {
            AgentdProcessIdentity actual = fixture.identity;
            AgentdProcessIdentity stale = new AgentdProcessIdentity(
                    actual.pid(), actual.startEpochMillis(), actual.nativeStartToken(), actual.releaseDirectory(),
                    actual.executable(), new AgentLaunchId(UUID.randomUUID()), actual.generation());
            Files.writeString(fixture.lock, lockText(stale));
            Path staleRecord = fixture.record.getParent().resolve(recordName(stale));
            Files.writeString(staleRecord, AgentdProcessRecord.serialize(stale));
            ownerOnly(staleRecord, "rw-------");

            assertThatThrownBy(() -> fixture.control.terminate(stale, options()))
                    .isInstanceOf(ProvisioningException.class)
                    .satisfies(error -> assertThat(((ProvisioningException) error).failure())
                            .isEqualTo(ProvisioningFailure.UNCERTAIN_IDENTITY));
            assertThat(fixture.owner.isAlive()).isTrue();
        }
    }

    @Test
    void signalsOnlyTheVerifiedProcessAndLeavesItsDetachedChildAlive(@TempDir Path root) throws Exception {
        try (Fixture fixture = fixture(root)) {
            fixture.control.terminate(fixture.identity, options());
            assertThat(fixture.owner.isAlive()).isFalse();
            assertThat(fixture.detached.isAlive()).isTrue();
        }
    }

    private static void assertFailure(Fixture fixture, ProvisioningFailure failure) {
        assertThatThrownBy(() -> fixture.control.inspect(fixture.identity))
                .isInstanceOf(ProvisioningException.class)
                .satisfies(error -> assertThat(((ProvisioningException) error).failure()).isEqualTo(failure));
    }

    private static Fixture fixture(Path root) throws Exception {
        Path state = Files.createDirectory(root.resolve("state"));
        Path install = Files.createDirectory(root.resolve("install"));
        Path identities = Files.createDirectory(install.resolve("identities"));
        Path release = Files.createDirectories(install.resolve("releases/1"));
        ownerOnly(state, "rwx------");
        ownerOnly(identities, "rwx------");
        Path lock = Files.createFile(state.resolve("agentd.lock"));
        ownerOnly(lock, "rw-------");
        Path helper = BundledSessionHost.install(root);
        Process pythonLocation = new ProcessBuilder("python3", "-c", "import sys;print(sys.executable)").start();
        Path python = Path.of(new String(pythonLocation.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .strip());
        assertThat(pythonLocation.waitFor()).isZero();
        Path agentd = Files.copy(python, release.resolve("agentd"));
        ownerOnly(agentd, "rwx------");
        String program = "import fcntl,subprocess,sys,time; "
                + "f=open(sys.argv[1],'r+'); fcntl.lockf(f,fcntl.LOCK_EX); "
                + "c=subprocess.Popen(['sleep','60'],start_new_session=True); print(c.pid,flush=True); "
                + "sys.stdin.readline(); fcntl.lockf(f,fcntl.LOCK_UN); print('unlocked',flush=True); "
                + "time.sleep(60)";
        Process owner = new ProcessBuilder(agentd.toString(), "-c", program, lock.toString(),
                "--launch-id", LAUNCH.value().toString()).start();
        try {
            BufferedReader output = new BufferedReader(
                    new InputStreamReader(owner.getInputStream(), StandardCharsets.UTF_8));
            ProcessHandle child = ProcessHandle.of(Long.parseLong(output.readLine())).orElseThrow();
            long pid = owner.pid();
            String stat = Files.readString(Path.of("/proc", Long.toString(pid), "stat"));
            String token = stat.substring(stat.lastIndexOf(") ") + 2).split(" ")[19];
            AgentdProcessIdentity identity = new AgentdProcessIdentity(
                    pid, 1_000, token, release.toString(), agentd.toString(), LAUNCH, new AgentGeneration(1));
            Files.writeString(lock, lockText(identity));
            Path record = identities.resolve(recordName(identity));
            Files.writeString(record, AgentdProcessRecord.serialize(identity));
            ownerOnly(record, "rw-------");
            RemoteAgentdProcessControl control = new RemoteAgentdProcessControl(
                    new LocalShellExecutor(), RemotePlatform.LINUX_X86_64, state.toString(), install.toString(),
                    helper.toString(), System::nanoTime, Thread::sleep);
            return new Fixture(owner, child, output, control, identity, lock, record);
        } catch (Exception error) {
            owner.destroyForcibly().waitFor();
            throw error;
        }
    }

    private static void ownerOnly(Path path, String mode) throws Exception {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(mode));
    }

    private static AgentdRecoveryOptions options() {
        return new AgentdRecoveryOptions(
                Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(2),
                Duration.ofSeconds(2), Duration.ofMillis(1), Duration.ofMillis(1), 1);
    }

    private static String recordName(AgentdProcessIdentity identity) {
        return identity.generation().value() + "-" + identity.launchId().value() + ".identity";
    }

    private static String lockText(AgentdProcessIdentity identity) {
        return "version=2\npid=" + identity.pid() + "\nstartEpochMillis=" + identity.startEpochMillis()
                + "\nlaunchId=" + identity.launchId().value() + "\ngeneration="
                + identity.generation().value() + "\nexecutable=" + identity.executable() + "\n";
    }

    private record Fixture(Process owner, ProcessHandle detached, BufferedReader output,
                           RemoteAgentdProcessControl control, AgentdProcessIdentity identity,
                           Path lock, Path record) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            owner.destroyForcibly().waitFor();
            detached.destroyForcibly();
        }
    }
}
