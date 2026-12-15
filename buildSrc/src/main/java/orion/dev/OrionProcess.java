package orion.dev;

import org.apache.tools.ant.types.Commandline;
import org.gradle.api.Project;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.bundling.Jar;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

public final class OrionProcess extends JavaProcess {
    public static final class OrionOption {
        public static final Option<String, OrionOption> BIND_ADDRESS =
                new Option<>(String.class, v -> new OrionOption(p -> p.host.set(v)));
        public static final Option<Integer, OrionOption> HTTP_PORT =
                new Option<>(Integer.class, v -> new OrionOption(p -> p.http = p.port(p.host, v, "ORION_HTTP_PORT")));
        public static final Option<Integer, OrionOption> SSH_PORT =
                new Option<>(Integer.class, v -> new OrionOption(p -> p.ssh = p.port(p.host, v, "ORION_SSH_PORT")));
        public static final Option<Integer, OrionOption> GIT_PORT =
                new Option<>(Integer.class, v -> new OrionOption(p -> p.git = p.port(p.host, v, "ORION_GIT_PORT")));
        public static final Option<Boolean, OrionOption> CREATE_IF_MISSING =
                new Option<>(Boolean.class, v -> new OrionOption(p -> p.init = v));
        public static final Option<File, OrionOption> CONFIG =
                new Option<>(File.class, v -> new OrionOption(p -> p.config = v));

        private final Consumer<OrionProcess> apply;

        private OrionOption(Consumer<OrionProcess> apply) {
            this.apply = apply;
        }
    }

    public void arg(OrionOption option) {
        option.apply.accept(this);
    }

    private final Property<String> host = project.getObjects().property(String.class);
    private boolean init;
    private File config;
    private Path traceRules;
    private Path defaults;
    private Port http;
    private Port ssh;
    private Port git;

    public OrionProcess(Project root) {
        super(root, ":bootstrap", "server", "pro.deta.orion.App");
        String options = project.getProviders().environmentVariable("ORION_SERVER_JAVA_OPTS").getOrElse("");
        jvmArgs.addAll(Commandline.translateCommandline(options));
    }

    public void trace(String defaultRules) {
        Project root = project.getRootProject();
        String path = root.getProviders().gradleProperty("serverTraceRules")
                .orElse(root.getProviders().environmentVariable("SERVER_TRACE")
                        .filter("1"::equals).map(enabled -> "target/server-traces/git.trace")).getOrNull();
        if (path == null) {
            return;
        }
        traceRules = root.file(path).toPath();
        defaults = root.file(defaultRules).toPath();
        for (String option : jvmArgs.get()) {
            if (option.startsWith("-javaagent:") && option.contains("/trace-agent-")) {
                return;
            }
        }
        run.configure(task -> {
            var agent = root.project(":trace-agent").getTasks().named("shadowJar", Jar.class);
            task.dependsOn(agent);
            jvmArgs.add(agent.flatMap(Jar::getArchiveFile)
                    .map(file -> "-javaagent:" + file.getAsFile() + "=" + traceRules.getParent()));
        });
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
    protected List<String> arguments() {
        List<String> args = super.arguments();
        args.add(0, "run");
        if (init) {
            args.add(1, "--create-if-missing");
        }
        if (config != null) {
            args.addAll(List.of("--config", config.getAbsolutePath()));
        }
        args.addAll(List.of("--bind-address", host.get(), "--http-port", Integer.toString(http.number()),
                "--ssh-port", Integer.toString(ssh.number()), "--git-port", Integer.toString(git.number())));
        return args;
    }
}
