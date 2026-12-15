package orion.dev;

import org.gradle.api.GradleException;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Internal;
import org.gradle.work.DisableCachingByDefault;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.util.List;
import java.util.Map;

@DisableCachingByDefault(because = "Starts Vite")
public abstract class ViteProcess extends DevProcess {
    private final File directory = getProject().getProjectDir();
    private final File browser = getProject().getRootProject().file("make/open-dev-ui.js");
    private Port http;
    private OrionProcess backend;

    @Internal public abstract Property<String> getHost();
    @Internal public abstract Property<Boolean> getOpen();

    public void http(int number, String variable) {
        http = port(getHost(), number, variable);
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
        ProcessBuilder builder = new ProcessBuilder("node", vite, "--host", getHost().get(),
                "--port", Integer.toString(http.number()), "--strictPort").directory(directory);
        Map<String, String> env = builder.environment();
        env.put("VITE_BACKEND_URL", backend.http().httpUrl("").toString());
        env.put("ORION_SSH_HOST", backend.ssh().connectHost());
        env.put("ORION_SSH_PORT", Integer.toString(backend.ssh().number()));
        if (getOpen().getOrElse(false)) {
            builder.command().add("--open");
            if (env.getOrDefault("BROWSER", "").isEmpty()) {
                env.put("BROWSER", browser.getAbsolutePath());
            }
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
