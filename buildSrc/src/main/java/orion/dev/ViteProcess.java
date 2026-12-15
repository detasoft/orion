package orion.dev;

import org.gradle.api.Project;
import org.gradle.api.GradleException;
import org.gradle.api.provider.Property;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public final class ViteProcess extends DevProcess {
    public static final class ViteOption {
        public static final Option<String, ViteOption> HOST =
                new Option<>(String.class, v -> new ViteOption(p -> p.host.set(v)));
        public static final Option<Integer, ViteOption> PORT =
                new Option<>(Integer.class, v -> new ViteOption(p -> p.http = p.port(p.host, v, "VITE_PORT")));
        public static final Option<Boolean, ViteOption> OPEN =
                new Option<>(Boolean.class, v -> new ViteOption(p -> p.open = v));

        private final Consumer<ViteProcess> apply;

        private ViteOption(Consumer<ViteProcess> apply) {
            this.apply = apply;
        }
    }

    public void arg(ViteOption option) {
        option.apply.accept(this);
    }

    private final Property<String> host = project.getObjects().property(String.class);
    private final File directory = project.getProjectDir();
    private final File browser = project.getRootProject().file("make/open-dev-ui.js");
    private Port http;
    private OrionProcess backend;
    private boolean open;

    public ViteProcess(Project root) {
        super(root, ":ui", "vite");
    }

    public void backend(OrionProcess backend) {
        this.backend = backend;
    }

    @Override
    protected List<Port> listeners() {
        return List.of(http);
    }

    @Override
    protected ProcessBuilder command() {
        String vite = "node_modules/vite/bin/vite.js";
        if (!new File(directory, vite).isFile()) {
            throw new GradleException("Install Vite first with npm --prefix net/frontend/ui ci");
        }
        ProcessBuilder builder = new ProcessBuilder("node", vite, "--host", host.get(),
                "--port", Integer.toString(http.number()), "--strictPort").directory(directory);
        if (open) {
            builder.command().add("--open");
        }
        Map<String, String> env = builder.environment();
        env.put("VITE_BACKEND_URL", backend.http().httpUrl("").toString());
        env.put("ORION_SSH_HOST", backend.ssh().connectHost());
        env.put("ORION_SSH_PORT", Integer.toString(backend.ssh().number()));
        if (open && env.getOrDefault("BROWSER", "").isEmpty()) {
            env.put("BROWSER", browser.getAbsolutePath());
        }
        return builder;
    }

    @Override
    public boolean ready() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) http.httpUrl("/@vite/client").toURL()
                .openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(200);
        connection.setReadTimeout(500);
        connection.setInstanceFollowRedirects(false);
        try {
            return connection.getResponseCode() == 200 && connection.getContentType() != null
                    && connection.getContentType().contains("javascript");
        } catch (IOException ignored) {
            return false;
        } finally {
            connection.disconnect();
        }
    }
}
