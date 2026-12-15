package orion.dev;

import org.gradle.work.DisableCachingByDefault;

import java.util.List;

@DisableCachingByDefault(because = "Starts AgentD")
public abstract class AgentProcess extends JavaProcess {
    private OrionProcess server;

    public AgentProcess() {
        super("pro.deta.orion.agentd.LocalAgentMain");
    }

    public void server(OrionProcess server) {
        this.server = server;
        dependsOn(server);
    }

    @Override
    protected void addArguments(List<String> command) {
        command.addAll(getArguments().get());
        command.addAll(List.of("--allow-unsecure", "--server", server.http().httpUrl("").toString(),
                "--ssh-port", Integer.toString(server.ssh().number())));
    }
}
