package orion.dev;

import org.gradle.api.GradleException;
import org.gradle.api.provider.Provider;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;

public record Port(Provider<String> host, Provider<String> value, String variable) {
    public int number() {
        try {
            int port = Integer.parseInt(value.get());
            if (port > 0 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // Report the setting name for both invalid syntax and out-of-range values.
        }
        throw new GradleException(variable + " must be a port number between 1 and 65535");
    }

    public String connectHost() {
        return switch (host.get()) {
            case "0.0.0.0" -> "127.0.0.1";
            case "::" -> "::1";
            default -> host.get();
        };
    }

    public URI httpUrl(String path) {
        try {
            return new URI("http", null, connectHost(), number(), path, null, null);
        } catch (URISyntaxException failure) {
            throw new GradleException("Invalid host: " + host.get(), failure);
        }
    }

    void checkAvailable(String service) {
        int port = number();
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName(host.get()), port));
        } catch (IOException failure) {
            throw new GradleException(service + ": cannot bind " + variable + " at " + host.get() + ":" + port, failure);
        }
    }

    boolean listening() throws IOException {
        for (InetAddress address : InetAddress.getAllByName(connectHost())) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(address, number()), 200);
                return true;
            } catch (IOException ignored) {
                // A hostname can resolve to both IPv4 and IPv6.
            }
        }
        return false;
    }
}
