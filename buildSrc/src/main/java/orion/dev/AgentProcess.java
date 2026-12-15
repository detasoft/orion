package orion.dev;

import org.gradle.api.Project;

import java.util.List;
import java.util.function.Consumer;

public final class AgentProcess extends JavaProcess {
    public static final class AgentOption {
        public static final Option<OrionProcess, AgentOption> SERVER =
                new Option<>(OrionProcess.class, v -> new AgentOption(p -> p.server = v));
        public static final Option<Boolean, AgentOption> ALLOW_UNSECURE =
                new Option<>(Boolean.class, v -> new AgentOption(p -> p.allowUnsecure = v));

        private final Consumer<AgentProcess> apply;

        private AgentOption(Consumer<AgentProcess> apply) {
            this.apply = apply;
        }
    }

    public void arg(AgentOption option) {
        option.apply.accept(this);
    }

    private OrionProcess server;
    private boolean allowUnsecure;

    public AgentProcess(Project root) {
        super(root, ":agentd", "agent", "pro.deta.orion.agentd.LocalAgentMain");
        run.configure(task -> task.dependsOn(server.run));
    }

    @Override
    protected List<String> arguments() {
        List<String> args = super.arguments();
        if (allowUnsecure) {
            args.add("--allow-unsecure");
        }
        args.addAll(List.of("--server", server.http().httpUrl("").toString(),
                "--ssh-port", Integer.toString(server.ssh().number())));
        return args;
    }
}
