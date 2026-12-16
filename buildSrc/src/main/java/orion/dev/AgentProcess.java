package orion.dev;

import org.gradle.api.Project;

import java.util.List;

public final class AgentProcess extends JavaProcess {
    private OrionProcess server;
    private boolean allowUnsecure;

    public AgentProcess(Project owner) {
        super(owner, ":agent:agentd", "agent", "pro.deta.orion.agentd.LocalAgentMain");
        run.configure(task -> task.dependsOn(server.run));
    }

    public void setBackend(OrionProcess server) {
        this.server = server;
    }

    public void setAllowUnsecure(boolean enabled) {
        allowUnsecure = enabled;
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
