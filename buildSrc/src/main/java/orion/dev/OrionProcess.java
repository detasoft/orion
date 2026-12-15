package orion.dev;

import org.apache.tools.ant.types.Commandline;
import org.gradle.api.Project;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Internal;
import org.gradle.work.DisableCachingByDefault;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

@DisableCachingByDefault(because = "Starts Orion")
public abstract class OrionProcess extends JavaProcess {
    private final Provider<String> initialize = getProject().getProviders().environmentVariable("ORION_SERVER_INIT");
    private Path traceRules;
    private Path defaults;
    private Port http;
    private Port ssh;
    private Port git;

    public OrionProcess() {
        super("pro.deta.orion.App");
        String options = getProject().getProviders().environmentVariable("ORION_SERVER_JAVA_OPTS").getOrElse("");
        getJvmArgs().addAll(Commandline.translateCommandline(options));
    }

    @Internal public abstract Property<String> getHost();

    public void trace(String defaultRules) {
        Project root = getProject().getRootProject();
        String path = root.getProviders().gradleProperty("serverTraceRules")
                .orElse(root.getProviders().environmentVariable("SERVER_TRACE")
                        .filter("1"::equals).map(enabled -> "target/server-traces/git.trace")).getOrNull();
        if (path == null) {
            return;
        }
        traceRules = root.file(path).toPath();
        defaults = root.file(defaultRules).toPath();
        for (String option : getJvmArgs().get()) {
            if (option.startsWith("-javaagent:") && option.contains("/trace-agent-")) {
                return;
            }
        }
        var agent = root.project(":trace-agent").getTasks().named("shadowJar", Jar.class);
        dependsOn(agent);
        getJvmArgs().add(agent.flatMap(Jar::getArchiveFile)
                .map(file -> "-javaagent:" + file.getAsFile() + "=" + traceRules.getParent()));
    }

    @Override
    protected ProcessBuilder command() throws IOException {
        ProcessBuilder builder = super.command();
        if (traceRules != null) {
            Files.createDirectories(traceRules.getParent());
            try {
                Files.copy(defaults, traceRules);
            } catch (FileAlreadyExistsException ignored) {
                // Preserve rules edited by the developer or uploaded over SSH.
            }
            builder.command().add(1, "-Dorion.trace.rules=" + traceRules);
        }
        return builder;
    }

    public void http(int number, String variable) {
        http = port(getHost(), number, variable);
    }

    public void ssh(int number, String variable) {
        ssh = port(getHost(), number, variable);
    }

    public void git(int number, String variable) {
        git = port(getHost(), number, variable);
    }

    public Port http() {
        return http;
    }

    public Port ssh() {
        return ssh;
    }

    @Override
    protected List<Port> listeners() {
        return List.of(http, ssh, git);
    }

    @Override
    protected void addArguments(List<String> command) {
        command.add("run");
        if ("1".equals(initialize.getOrNull())) {
            command.add("--create-if-missing");
        }
        command.addAll(getArguments().get());
        command.addAll(List.of("--bind-address", getHost().get(), "--http-port", Integer.toString(http.number()),
                "--ssh-port", Integer.toString(ssh.number()), "--git-port", Integer.toString(git.number())));
    }
}
