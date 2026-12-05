package pro.deta.orion.provisioning;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.function.LongSupplier;

public final class RemoteAgentdProcessControl {
    public enum ProcessState { MATCHING, GONE }

    private final RemoteCommandExecutor executor;
    private final RemotePlatform platform;
    private final String stateDirectory;
    private final String installRoot;
    private final String helper;
    private final LongSupplier nanoTime;
    private final AgentdSleeper sleeper;

    public RemoteAgentdProcessControl(
            RemoteCommandExecutor executor,
            RemotePlatform platform,
            String stateDirectory,
            String installRoot,
            String helper,
            LongSupplier nanoTime,
            AgentdSleeper sleeper) {
        if (executor == null || platform == null || nanoTime == null || sleeper == null) {
            throw new IllegalArgumentException("Remote AgentD process control arguments must not be null");
        }
        this.executor = executor;
        this.platform = platform;
        this.stateDirectory = requireAbsolute(stateDirectory);
        this.installRoot = requireAbsolute(installRoot);
        this.helper = requireAbsolute(helper);
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    public ProcessState inspect(AgentdProcessIdentity expected) throws ProvisioningException {
        requireSupported(expected, "inspection");
        RemoteCommandResult result = execute("inspect", expected);
        if (result.exitCode() == 3) {
            return ProcessState.GONE;
        }
        requireSuccess(result, "inspection", expected);
        try {
            AgentdProcessIdentity actual = AgentdProcessRecord.parse(result.stdoutText());
            if (!expected.equals(actual)) {
                throw failure(ProvisioningFailure.UNCERTAIN_IDENTITY, "AgentD identity inspection disagreed");
            }
            return ProcessState.MATCHING;
        } catch (IllegalArgumentException malformed) {
            throw new ProvisioningException(
                    ProvisioningFailure.MALFORMED_IDENTITY, "AgentD identity response is malformed", malformed);
        }
    }

    void proveUnpublishedIdentity(AgentdProcessIdentity expected) throws ProvisioningException {
        requireSupported(expected, "unpublished lock inspection");
        RemoteCommandResult result = execute("prove", expected);
        requireSuccess(result, "unpublished lock inspection", expected);
    }

    public void terminate(AgentdProcessIdentity expected, AgentdRecoveryOptions options)
            throws ProvisioningException, InterruptedException {
        requireSupported(expected, "termination");
        RemoteCommandResult term = execute("term", expected);
        if (isGone(term)) {
            return;
        }
        requireSuccess(term, "TERM", expected);
        if (awaitExit(expected, options.terminationGrace())) {
            return;
        }
        RemoteCommandResult kill = execute("kill", expected);
        if (isGone(kill)) {
            return;
        }
        requireSuccess(kill, "KILL", expected);
        if (!awaitExit(expected, options.killConfirmationTimeout())) {
            throw failure(ProvisioningFailure.TERMINATION_TIMEOUT,
                    "AgentD PID " + expected.pid() + " did not terminate within configured bounds");
        }
    }

    private boolean awaitExit(AgentdProcessIdentity expected, Duration timeout)
            throws ProvisioningException, InterruptedException {
        long deadline = saturatingAdd(nanoTime.getAsLong(), timeout.toNanos());
        do {
            RemoteCommandResult probe = execute("live", expected);
            if (isGone(probe)) {
                return true;
            }
            requireSuccess(probe, "termination confirmation", expected);
            if (nanoTime.getAsLong() >= deadline) {
                return false;
            }
            sleeper.sleep(Duration.ofMillis(25));
        } while (true);
    }

    RemoteCommandResult observe(AgentdProcessLockMetadata lock) throws ProvisioningException {
        return execute("observe", lock.pid(), lock.launchId().value().toString(), lock.executable(), "", "",
                lockText(lock.pid(), lock.startEpochMillis(), lock.launchId().value().toString(),
                        lock.generation().value(), lock.executable()), "");
    }

    private RemoteCommandResult execute(String mode, AgentdProcessIdentity expected) throws ProvisioningException {
        boolean published = !mode.equals("prove") && !mode.equals("live");
        String launchId = expected.launchId().value().toString();
        String record = published
                ? installRoot + "/identities/" + expected.generation().value() + "-" + launchId + ".identity" : "";
        return execute(mode, expected.pid(), launchId, expected.executable(), expected.nativeStartToken(), record,
                lockText(expected.pid(), expected.startEpochMillis(), launchId,
                        expected.generation().value(), expected.executable()),
                published ? AgentdProcessRecord.serialize(expected) : "");
    }

    private RemoteCommandResult execute(String mode, long pid, String launchId, String executable,
            String token, String record, String lockBytes, String recordBytes) throws ProvisioningException {
        String command = PosixShell.quote(helper) + " agentd-process " + mode + " " + pid + " "
                + PosixShell.quote(launchId) + " " + PosixShell.quote(executable) + " " + PosixShell.quote(token)
                + " " + PosixShell.quote(stateDirectory + "/agentd.lock") + " " + PosixShell.quote(record);
        byte[] input = mode.equals("live") ? new byte[0]
                : (lockBytes + '\0' + recordBytes).getBytes(StandardCharsets.UTF_8);
        return executor.execute(command, input);
    }

    private static String lockText(long pid, long startEpochMillis, String launchId, long generation,
            String executable) {
        return "version=2\npid=" + pid + "\nstartEpochMillis=" + startEpochMillis + "\nlaunchId=" + launchId
                + "\ngeneration=" + generation + "\nexecutable=" + executable + "\n";
    }

    private static void requireSuccess(
            RemoteCommandResult result,
            String phase,
            AgentdProcessIdentity expected) throws ProvisioningException {
        if (result.exitCode() == 0) {
            return;
        }
        ProvisioningFailure failure = switch (result.exitCode()) {
            case 3 -> ProvisioningFailure.UNCERTAIN_IDENTITY;
            case 79 -> ProvisioningFailure.UNSAFE_IDENTITY;
            case 80 -> ProvisioningFailure.UNCERTAIN_IDENTITY;
            case 81 -> ProvisioningFailure.SIGNAL_PRIVILEGE;
            case 82 -> ProvisioningFailure.UNCERTAIN_IDENTITY;
            default -> ProvisioningFailure.MALFORMED_IDENTITY;
        };
        throw failure(failure, "AgentD " + phase + " failed for PID " + expected.pid()
                + " (lock " + expected.launchId().value() + "): " + bounded(result.stderrText()));
    }

    private static boolean isGone(RemoteCommandResult result) {
        return result.exitCode() == 3;
    }

    private static ProvisioningException failure(ProvisioningFailure failure, String message) {
        return new ProvisioningException(failure, message);
    }

    private static String bounded(String value) {
        return value.length() <= 512 ? value : value.substring(0, 512);
    }

    private static String requireAbsolute(String path) {
        if (path == null || !path.startsWith("/") || path.indexOf('\0') >= 0
                || path.indexOf('\r') >= 0 || path.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("Remote AgentD path must be absolute");
        }
        return path.endsWith("/") && path.length() > 1 ? path.substring(0, path.length() - 1) : path;
    }

    private void requireSupported(AgentdProcessIdentity expected, String phase) throws ProvisioningException {
        if (platform == RemotePlatform.MACOS_X86_64 || platform == RemotePlatform.MACOS_AARCH64) {
            throw failure(
                    ProvisioningFailure.UNCERTAIN_IDENTITY,
                    "AgentD " + phase + " is unsupported on macOS because exact native process identity "
                            + "cannot be proven safely for PID " + expected.pid());
        }
    }

    private static long saturatingAdd(long value, long addition) {
        long result = value + addition;
        return result < value ? Long.MAX_VALUE : result;
    }
}
