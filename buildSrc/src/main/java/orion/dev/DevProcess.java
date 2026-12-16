package orion.dev;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.work.DisableCachingByDefault;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public abstract class DevProcess {
    protected final Project project;
    public final String serviceName;
    public final Path stateDirectory;
    public final TaskProvider<Run> run;

    @DisableCachingByDefault(because = "Starts a local development process")
    public abstract static class Run extends DefaultTask {
        private DevProcess process;

        @TaskAction
        public void start() throws IOException, InterruptedException {
            process.startProcess();
        }
    }

    DevProcess(Project owner, String module, String service) {
        project = owner.project(module);
        Project root = owner.getRootProject();
        serviceName = service;
        stateDirectory = root.file(root.getProviders().environmentVariable("ORION_DEV_DIR")
                .getOrElse(System.getProperty("user.home") + "/.local/state/orion/dev")).toPath();
        String name = "run" + Character.toUpperCase(service.charAt(0)) + service.substring(1);
        run = owner.getTasks().register(name, Run.class, task -> {
            task.setGroup("application");
            task.process = this;
        });
    }

    protected Port port(Property<String> host, int number, String variable) {
        return new Port(host, project.getProviders().environmentVariable(variable).orElse(Integer.toString(number)),
                variable);
    }

    protected abstract ProcessBuilder command() throws IOException;

    protected List<Port> listeners() {
        return List.of();
    }

    public boolean ready() throws IOException {
        for (Port port : listeners()) {
            if (!port.listening()) {
                return false;
            }
        }
        return true;
    }

    public String endpoints() {
        List<Port> ports = listeners();
        if (ports.isEmpty()) {
            return "-";
        }
        StringJoiner numbers = new StringJoiner(",");
        for (Port port : ports) {
            numbers.add(Integer.toString(port.number()));
        }
        return ports.get(0).host().get() + " " + numbers;
    }

    private Path file(String suffix) {
        return stateDirectory.resolve(serviceName + suffix);
    }

    public Long readPid() throws IOException {
        Path path = file(".pid");
        if (!Files.isRegularFile(path)) {
            return null;
        }
        try {
            long pid = Long.parseLong(Files.readString(path).trim());
            return pid > 0 ? pid : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static ProcessHandle liveProcess(Long pid) {
        return pid == null ? null : ProcessHandle.of(pid).filter(ProcessHandle::isAlive).orElse(null);
    }

    public void stopProcess() throws Exception {
        ProcessHandle process = liveProcess(readPid());
        if (process != null) {
            process.destroy();
            try {
                process.onExit().get(10, TimeUnit.SECONDS);
            } catch (TimeoutException failure) {
                throw new GradleException(serviceName + ": PID " + process.pid() + " did not stop", failure);
            }
            project.getLogger().quiet("{}: stopped (PID {})", serviceName, process.pid());
        }
        Files.deleteIfExists(file(".pid"));
    }

    private Path privateLog(String suffix) throws IOException {
        Path path = file(suffix);
        var permissions = PosixFilePermissions.fromString("rw-------");
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(permissions));
        } catch (FileAlreadyExistsException ignored) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new GradleException("Expected a regular log file: " + path);
            }
            Files.setPosixFilePermissions(path, permissions);
        }
        return path;
    }

    private void startProcess() throws IOException, InterruptedException {
        String service = serviceName;
        if (liveProcess(readPid()) != null) {
            project.getLogger().quiet("{} is already running. See: {}", service, file(".pid").getParent());
            return;
        }
        for (Port port : listeners()) {
            port.checkAvailable(service);
        }
        ProcessBuilder builder = command();
        Path pid = file(".pid");
        Files.createDirectories(pid.getParent());
        Files.deleteIfExists(pid);
        Path stdout = privateLog(".log");
        Path stderr = privateLog(".err.log");
        Process process = builder.redirectOutput(ProcessBuilder.Redirect.appendTo(stdout.toFile()))
                .redirectError(ProcessBuilder.Redirect.appendTo(stderr.toFile())).start();
        boolean recorded = false;
        try {
            process.getOutputStream().close();
            long started = System.nanoTime();
            while (process.isAlive()) {
                long elapsed = System.nanoTime() - started;
                if (listeners().isEmpty() ? elapsed >= TimeUnit.SECONDS.toNanos(2) : ready()) {
                    if (!process.isAlive()) {
                        break;
                    }
                    Files.writeString(pid, process.pid() + "\n");
                    recorded = true;
                    project.getLogger().quiet("{}: PID {}. Logs: {}, {}", service, process.pid(), stdout, stderr);
                    return;
                }
                if (elapsed >= TimeUnit.SECONDS.toNanos(60)) {
                    throw new GradleException(service + " did not become ready within 60 seconds. See: " + stderr);
                }
                process.waitFor(100, TimeUnit.MILLISECONDS);
            }
            throw new GradleException(service + " exited with code " + process.exitValue() + ". See: " + stderr);
        } finally {
            if (!recorded) {
                process.destroy();
            }
        }
    }
}
