package pro.deta.orion.transport.http;

import pro.deta.orion.acme.HttpsCertificateActivated;
import pro.deta.orion.config.OrionDocumentRevision;
import java.util.Set;

import jakarta.inject.Inject;
import pro.deta.orion.agent.server.AgentSessionServer;
import jakarta.inject.Singleton;
import jakarta.servlet.DispatcherType;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.jetty.server.*;
import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.server.handler.gzip.GzipHandler;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.eclipse.jetty.util.thread.QueuedThreadPool;
import pro.deta.orion.config.OrionConfigurationEditor;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.bootstrap.config.HttpTransportConfig;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.lifecycle.state.ServiceLifecycleStateMachineAdapter;
import pro.deta.orion.schema.orion.v2.OrionHttpsConfiguration;
import pro.deta.orion.schema.orion.v2.OrionHttpsConfiguration.ClientAuthentication;
import pro.deta.orion.keymaterial.KeyMaterialId;
import java.net.MalformedURLException;
import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import java.util.HashSet;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

@Slf4j
@Singleton
@Getter
public class JettyHTTPServer  implements ServiceLifecycleStateMachineAdapter.ServiceLifecycle {
    public static final String ROOT_CONTEXT_PATH = "/";
    private static final long STOP_TIMEOUT_MILLIS = 1_000;

    private final HttpTransportConfig httpTransportConfig;
    private final OrionConfigurationEditor editor;
    private final OrionKeyMaterial keyMaterial;
    private final AgentSessionServer agentServer;
    private final OrionHttpRouteServlet rootServlet;
    private final OrionAuthorizationFilter authorizationFilter;
    private final AtomicReference<Server> jettyServer = new AtomicReference<>();
    @Getter(lombok.AccessLevel.NONE)
    private volatile ActiveTls activeTls;
    @Getter(lombok.AccessLevel.NONE)
    private final AtomicReference<HttpsCertificateActivated> activatedCertificate = new AtomicReference<>();
    private volatile String certificateActivationError = "";

    @Inject
    public JettyHTTPServer(
            BootstrapConfiguration orionConfiguration,
            OrionConfigurationEditor editor,
            OrionKeyMaterial keyMaterial,
            OrionHttpRouteServlet rootServlet,
            OrionAuthorizationFilter authorizationFilter,
            AgentSessionServer agentServer) {
        this.httpTransportConfig = orionConfiguration.getTransport().getHttp();
        this.editor = editor;
        this.keyMaterial = keyMaterial;
        this.rootServlet = rootServlet;
        this.authorizationFilter = authorizationFilter;
        this.agentServer = agentServer;
    }

    public void onStart() {
        if (!isEnabled()) {
            return;
        }
        try {
            Server server = getNewServer();
            jettyServer.set(server);
            server.start();
            certificateActivationError = "";
        } catch (Exception e) {
            destroyFailedServer();
            throw new IllegalStateException("Cannot start Jetty HTTP server", e);
        }
        if (httpTransportConfig != null && httpTransportConfig.isEnabled()) {
            log.warn("HTTP Listening on http://{}:{}", httpTransportConfig.getAddress(), boundHttpPort());
        }
        httpsConfiguration(editor.current()).filter(OrionHttpsConfiguration::enabled).ifPresent(https ->
                log.warn("HTTPS Listening on https://{}:{}", https.address(), boundHttpsPort()));
    }

    public boolean isEnabled() {
        return (httpTransportConfig != null && httpTransportConfig.isEnabled())
                || httpsConfiguration(editor.current()).map(OrionHttpsConfiguration::enabled).orElse(false);
    }

    public boolean isRunning() {
        Server server = jettyServer.get();
        return server != null && server.isStarted();
    }

    public int boundHttpPort() {
        return boundPort("http");
    }

    public int boundHttpsPort() {
        return boundPort("https");
    }

    public String certificateActivationError() {
        return certificateActivationError;
    }

    boolean usesKeyMaterialResources(Set<String> resources) {
        ActiveTls current = activeTls;
        if (current == null) return false;
        return containsResource(resources, current.material().identity().alias());
    }

    private static boolean containsResource(Set<String> resources, String alias) {
        for (String resource : resources) {
            if (resource.equalsIgnoreCase(alias)) return true;
        }
        return false;
    }

    /** Keeps versions ACME activated without a new snapshot until a reload applies them. */
    boolean offerActivatedCertificate(HttpsCertificateActivated activated) {
        if (activated.snapshot() != editor.current()) return false;
        activatedCertificate.set(activated);
        return true;
    }

    void reloadHttpsCertificate() {
        ActiveTls current = activeTls;
        if (current == null || !isRunning()) return;
        try {
            // Read before the snapshot: an event offered later must survive the compareAndSet below.
            HttpsCertificateActivated activated = activatedCertificate.get();
            OrionDocumentRevision snapshot = editor.current();
            Optional<OrionHttpsConfiguration> configured = httpsConfiguration(snapshot);
            if (configured.isEmpty() || !configured.orElseThrow().enabled()) return;
            TlsSelection selected = current.snapshot() != snapshot
                    ? tlsMaterial(configured.orElseThrow())
                    : activated == null || activated.snapshot() != snapshot ? current.material()
                    : new TlsSelection(activated.identity(),
                            activated.issuer().or(current.material()::serverIssuerTrustAnchor),
                            current.material().clientTrustAnchors(), current.material().clientAuthentication());
            List<X509Certificate> chain = keyMaterial.read(selected.identity()).certificateChain();
            if (selected.equals(current.material()) && chain.equals(current.chain())) {
                activeTls = new ActiveTls(snapshot, selected, current.factory(), current.chain());
                if (activated != null) activatedCertificate.compareAndSet(activated, null);
                certificateActivationError = "";
                return;
            }
            SSLContext replacement = selected.createContext(keyMaterial);
            SSLContext previous = current.factory().getSslContext();
            try {
                current.factory().reload(factory -> {
                    current.factory().setWantClientAuth(
                            selected.clientAuthentication() == ClientAuthentication.WANT);
                    current.factory().setNeedClientAuth(
                            selected.clientAuthentication() == ClientAuthentication.REQUIRED);
                    factory.setSslContext(replacement);
                });
            } catch (Exception failure) {
                try {
                    current.factory().reload(factory -> {
                        current.factory().setWantClientAuth(
                                current.material().clientAuthentication() == ClientAuthentication.WANT);
                        current.factory().setNeedClientAuth(
                                current.material().clientAuthentication() == ClientAuthentication.REQUIRED);
                        factory.setSslContext(previous);
                    });
                } catch (Exception rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
            activeTls = new ActiveTls(snapshot, selected, current.factory(), List.copyOf(chain));
            if (activated != null) activatedCertificate.compareAndSet(activated, null);
            certificateActivationError = "";
        } catch (Exception failure) {
            certificateActivationError = "Could not activate the saved certificate. Retrying automatically.";
            throw new IllegalStateException("Cannot activate the saved HTTPS certificate", failure);
        }
    }

    void reloadHttpsCertificate(Set<String> resources) {
        if (usesKeyMaterialResources(resources)) reloadHttpsCertificate();
    }

    boolean usesConfiguration(OrionDocumentRevision snapshot) {
        return editor.current().equals(snapshot);
    }

    private record TlsSelection(KeyMaterialId identity, Optional<KeyMaterialId> serverIssuerTrustAnchor,
                                List<KeyMaterialId> clientTrustAnchors,
                                ClientAuthentication clientAuthentication) {
        SSLContext createContext(OrionKeyMaterial keys) throws GeneralSecurityException {
            return keys.createTlsContext(identity, serverIssuerTrustAnchor, clientTrustAnchors);
        }
    }

    private record ActiveTls(OrionDocumentRevision snapshot, TlsSelection material, SslContextFactory.Server factory,
                             List<X509Certificate> chain) {}

    private Server getNewServer() {
        try {
            QueuedThreadPool threadPool = new QueuedThreadPool(10, 2, 120);
            Server server = new Server(threadPool);
            server.setStopTimeout(STOP_TIMEOUT_MILLIS);
            server.setStopAtShutdown(false);
            GzipHandler gzipHandler = new GzipHandler();
            gzipHandler.setIncludedMimeTypes(
                    "text/html",
                    "text/plain",
                    "text/xml",
                    "text/css",
                    "application/json",
                    "application/javascript",
                    "text/javascript");
            ServletContextHandler context = new ServletContextHandler(ServletContextHandler.SESSIONS);
            context.setContextPath(ROOT_CONTEXT_PATH);
            context.insertHandler(gzipHandler);

            ServletHolder servletHolder = new ServletHolder(rootServlet);
            servletHolder.setAsyncSupported(true);
            context.addServlet(servletHolder, "/*");
            if (authorizationFilter != null) {
                FilterHolder filterHolder = new FilterHolder(authorizationFilter);
                filterHolder.setAsyncSupported(true);
                context.addFilter(
                        filterHolder,
                        authorizationFilter.filterPath(),
                        EnumSet.of(DispatcherType.REQUEST));
            }
            server.setHandler(context);

            enableHttpIfNeeded(server, httpTransportConfig);

            enableHttpsIfNeeded(server, editor.current());

            return server;
        } catch (Exception e) {
            log.error("Failed to initialize server", e);
            throw new RuntimeException("Failed to initialize server", e);
        }
    }

    private void enableHttpsIfNeeded(
            Server server, OrionDocumentRevision snapshot) throws GeneralSecurityException {
        Optional<OrionHttpsConfiguration> configured = httpsConfiguration(snapshot);
        if (configured.isEmpty() || !configured.orElseThrow().enabled()) {
            return;
        }
        OrionHttpsConfiguration https = configured.orElseThrow();
        TlsSelection material = tlsMaterial(https);
        SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();
        List<X509Certificate> chain = keyMaterial.read(material.identity()).certificateChain();
        sslContextFactory.setSslContext(material.createContext(keyMaterial));
        activeTls = new ActiveTls(snapshot, material, sslContextFactory, List.copyOf(chain));
        sslContextFactory.setWantClientAuth(
                material.clientAuthentication() == ClientAuthentication.WANT);
        sslContextFactory.setNeedClientAuth(
                material.clientAuthentication() == ClientAuthentication.REQUIRED);

        HttpConfiguration httpConfiguration = new HttpConfiguration();
        HttpConnectionFactory http1 = new HttpConnectionFactory(httpConfiguration);
        HTTP2ServerConnectionFactory http2 = new AgentHttp2ConnectionFactory(
                httpConfiguration, () -> agentServer.replicationService());
        ALPNServerConnectionFactory alpn = new ALPNServerConnectionFactory(http2.getProtocol(), "http/1.1");
        alpn.setDefaultProtocol(http1.getProtocol());
        ServerConnector httpsConnector = new ServerConnector(
                server,
                new SslConnectionFactory(sslContextFactory, alpn.getProtocol()),
                alpn,
                http2,
                http1);
        httpsConnector.setName("https");
        httpsConnector.setHost(https.address());
        httpsConnector.setPort(https.port());
        server.addConnector(httpsConnector);
    }

    private void enableHttpIfNeeded(Server server, HttpTransportConfig httpTransportConfig) {
        if (httpTransportConfig != null && httpTransportConfig.isEnabled()) {
            HttpConfiguration configuration = new HttpConfiguration();
            ServerConnector httpConnector = new ServerConnector(server,
                    new HttpConnectionFactory(configuration),
                    AgentHttp2ConnectionFactory.cleartext(configuration, () -> agentServer.replicationService()));
            httpConnector.setName("http");
            httpConnector.setHost(httpTransportConfig.getAddress());
            httpConnector.setPort(httpTransportConfig.getPort());
            httpConnector.setAcceptQueueSize(httpTransportConfig.getBacklog());
            server.addConnector(httpConnector);
        }
    }

    private int boundPort(String name) {
        Server server = jettyServer.get();
        if (server == null) {
            return 0;
        }
        for (Connector connector : server.getConnectors()) {
            if (connector instanceof ServerConnector serverConnector && name.equals(connector.getName())) {
                return serverConnector.getLocalPort();
            }
        }
        return 0;
    }

    private void destroyFailedServer() {
        activeTls = null;
        Server server = jettyServer.getAndSet(null);
        if (server == null) {
            return;
        }
        try {
            server.stop();
        } catch (Exception e) {
            log.warn("Failed to stop Jetty server after startup failure", e);
        }
        try {
            server.destroy();
        } catch (Exception e) {
            log.warn("Failed to destroy Jetty server after startup failure", e);
        }
    }

    public void onStop() {
        activeTls = null;
        Server server = jettyServer.getAndSet(null);
        if (server == null) {
            return;
        }
        try {
            server.stop();
        } catch (TimeoutException e) {
            log.warn("Jetty graceful shutdown timed out after {} ms; destroying server", STOP_TIMEOUT_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while stopping Jetty server; destroying server", e);
        } catch (Exception e) {
            log.error("Failed to stop Jetty server", e);
        } finally {
            try {
                server.destroy();
            } catch (Exception e) {
                log.warn("Failed to destroy Jetty server", e);
            }
        }
    }

    public URL relativiseHttp(String path) throws MalformedURLException {
        int boundPort = boundHttpPort();
        int port = boundPort > 0 ? boundPort : httpTransportConfig.getPort();
        return new URL("http://%s:%d%s".formatted(httpTransportConfig.getAddress(), port, path));
    }

    public URL relativiseHttps(String path) throws MalformedURLException {
        OrionHttpsConfiguration https = httpsConfiguration(editor.current())
                .orElseThrow(() -> new IllegalStateException("HTTPS configuration is not configured"));
        int boundPort = boundHttpsPort();
        int port = boundPort > 0 ? boundPort : https.port();
        return new URL("https://%s:%d%s".formatted(https.address(), port, path));
    }

    private static Optional<OrionHttpsConfiguration> httpsConfiguration(OrionDocumentRevision snapshot) {
        return snapshot.result().valueOrFailure("Cannot read configuration document").system().https();
    }

    private TlsSelection tlsMaterial(OrionHttpsConfiguration https) throws GeneralSecurityException {
        KeyMaterialId identity = https.identity().map(keyMaterial::resolve).orElseThrow(
                () -> new IllegalStateException("Enabled HTTPS requires identity material"));
        keyMaterial.require(identity, Set.of(KeyMaterialPurpose.TLS_IDENTITY), KeyMaterialAlgorithm.RSA);
        List<KeyMaterialId> roots = https.clientTrustAnchors().stream().map(keyMaterial::resolve).toList();
        if (new HashSet<>(roots).size() != roots.size()) {
            throw new IllegalArgumentException("TLS client trust anchors must not contain duplicates");
        }
        for (KeyMaterialId root : roots) {
            keyMaterial.require(root, Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA);
        }
        Optional<KeyMaterialId> issuer = https.serverIssuerTrustAnchor().map(keyMaterial::resolve);
        if (issuer.isPresent()) {
            keyMaterial.require(issuer.orElseThrow(),
                    Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA);
        }
        return new TlsSelection(identity, issuer, roots, https.clientAuthentication());
    }
}
