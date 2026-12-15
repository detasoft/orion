import groovy.transform.CompileStatic
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@CompileStatic
@DisableCachingByDefault(because = 'Starts a local process')
abstract class RunDevProcess extends DefaultTask {
    @Internal abstract Property<String> getServiceName()
    @Internal abstract DirectoryProperty getStateDirectory()
    @Internal abstract DirectoryProperty getWorkingDirectory()
    @Internal abstract ListProperty<String> getCommandLine()
    @Internal abstract MapProperty<String, String> getEnvironment()
    @Internal abstract Property<String> getHost()
    @Internal abstract MapProperty<String, Integer> getPorts()
    @Internal abstract Property<String> getClientPath()

    static String connectHost(String host) {
        switch (host) {
            case '0.0.0.0': return '127.0.0.1'
            case '::': return '::1'
            default: return host
        }
    }

    private File pidFile() {
        stateDirectory.file(serviceName.get() + '.pid').get().asFile
    }

    Long readPid() {
        File file = pidFile()
        def value = file.isFile() ? file.text.trim() : ''
        value.isLong() && value.toLong() > 0 ? value.toLong() : null
    }

    static ProcessHandle liveProcess(Long pid) {
        pid == null ? null : ProcessHandle.of(pid).filter { it.isAlive() }.orElse(null)
    }

    void stopProcess() {
        ProcessHandle process = liveProcess(readPid())
        if (process != null) {
            process.destroy()
            try {
                process.onExit().get(10, TimeUnit.SECONDS)
            } catch (TimeoutException failure) {
                throw new GradleException("${serviceName.get()}: PID ${process.pid()} did not stop", failure)
            }
            println "${serviceName.get()}: stopped (PID ${process.pid()})"
        }
        Files.deleteIfExists(pidFile().toPath())
    }

    private static boolean listening(String host, int portNumber) {
        for (InetAddress address : InetAddress.getAllByName(connectHost(host))) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, portNumber), 200)
                return true
            } catch (IOException ignored) {
                // Try the next address when the host resolves to both IPv4 and IPv6.
            }
        }
        false
    }

    boolean portsReady() {
        ports.get().values().every { listening(host.get(), it) }
    }

    private boolean clientReady() {
        URI client = new URI('http', null, connectHost(host.get()), ports.get().http, clientPath.get(), null, null)
        HttpURLConnection connection = (HttpURLConnection) client.toURL().openConnection(Proxy.NO_PROXY)
        connection.connectTimeout = 200
        connection.readTimeout = 500
        connection.instanceFollowRedirects = false
        try {
            return connection.responseCode == 200 && connection.contentType?.contains('javascript')
        } catch (IOException ignored) {
            return false
        } finally {
            connection.disconnect()
        }
    }

    private static File privateLog(File state, String name) {
        File log = new File(state, name)
        def path = log.toPath()
        def permissions = PosixFilePermissions.fromString('rw-------')
        try {
            Files.createFile(path, PosixFilePermissions.asFileAttribute(permissions))
        } catch (FileAlreadyExistsException ignored) {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new GradleException("Expected a regular log file: ${log}")
            }
            Files.setPosixFilePermissions(path, permissions)
        }
        log
    }

    @TaskAction
    void startProcess() {
        String service = serviceName.get()
        File state = stateDirectory.get().asFile
        Map<String, Integer> listeners = ports.get()
        String address = host.orNull
        File file = pidFile()
        if (liveProcess(readPid()) != null) {
            println "${service} is already running. See: ${state}"
            return
        }

        listeners.each { name, number ->
            try (ServerSocket socket = new ServerSocket()) {
                socket.reuseAddress = true
                socket.bind(new InetSocketAddress(InetAddress.getByName(address), number))
            } catch (IOException failure) {
                throw new GradleException("${service}: cannot bind ${name} at ${address}:${number}", failure)
            }
        }

        Files.createDirectories(state.toPath())
        Files.deleteIfExists(file.toPath())
        File stdout = privateLog(state, "${service}.log")
        File stderr = privateLog(state, "${service}.err.log")
        ProcessBuilder builder = new ProcessBuilder(commandLine.get()).directory(workingDirectory.get().asFile)
        builder.environment().putAll(environment.get())
        Process process = builder.redirectOutput(ProcessBuilder.Redirect.appendTo(stdout))
                .redirectError(ProcessBuilder.Redirect.appendTo(stderr)).start()
        process.outputStream.close()
        long started = System.nanoTime()
        def ready = {
            if (listeners.isEmpty()) {
                return System.nanoTime() - started >= TimeUnit.SECONDS.toNanos(2)
            }
            clientPath.present ? clientReady() : portsReady()
        }
        long deadline = started + TimeUnit.SECONDS.toNanos(60)
        while (!ready()) {
            if (process.waitFor(100, TimeUnit.MILLISECONDS)) {
                throw new GradleException("${service} exited with code ${process.exitValue()}. See: ${stderr}")
            }
            if (System.nanoTime() >= deadline) {
                process.destroy()
                throw new GradleException("${service} did not become ready within 60 seconds. See: ${stderr}")
            }
        }
        if (!process.isAlive()) {
            throw new GradleException("${service} exited with code ${process.exitValue()}. See: ${stderr}")
        }
        try {
            file.text = "${process.pid()}\n"
        } catch (IOException failure) {
            process.destroy()
            throw failure
        }
        println "${service}: PID ${process.pid()}. Logs: ${stdout}, ${stderr}"
    }
}
