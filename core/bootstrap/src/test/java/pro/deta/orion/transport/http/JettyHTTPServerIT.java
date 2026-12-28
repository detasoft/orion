package pro.deta.orion.transport.http;

import pro.deta.orion.util.VcChangeDescription;

import pro.deta.orion.util.VcRevision;
import pro.deta.orion.keymaterial.KeyMaterialOperation;
import pro.deta.orion.keymaterial.KeyMaterialCodec;

import pro.deta.orion.keymaterial.KeyMaterialRepository;

import pro.deta.orion.event.OrionEventManager;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http2.api.Session;
import org.eclipse.jetty.http2.api.Stream;
import org.eclipse.jetty.http2.client.HTTP2Client;
import org.eclipse.jetty.http2.frames.DataFrame;
import org.eclipse.jetty.http2.frames.HeadersFrame;
import org.eclipse.jetty.http2.frames.ResetFrame;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.agent.protocol.AgentAuthentication;
import pro.deta.orion.agent.protocol.AgentGeneration;
import pro.deta.orion.agent.protocol.AgentLabel;
import pro.deta.orion.agent.protocol.AgentInstanceId;
import pro.deta.orion.agent.protocol.AgentLaunchId;
import pro.deta.orion.agent.protocol.AgentMessage;
import pro.deta.orion.agent.protocol.AgentMessageRecord;
import pro.deta.orion.agent.protocol.AgentProtocolCodec;
import pro.deta.orion.agent.protocol.AgentProtocolDecoder;
import pro.deta.orion.agent.protocol.AgentProtocolLimits;
import pro.deta.orion.agent.protocol.AgentProtocolVersion;
import pro.deta.orion.agent.protocol.JournalFormatVersion;
import pro.deta.orion.agent.protocol.MachineInfo;
import pro.deta.orion.agent.protocol.ProtocolBytes;
import pro.deta.orion.agent.protocol.SequenceDecodeResult;
import pro.deta.orion.agent.protocol.SessionDescriptor;
import pro.deta.orion.agent.protocol.SessionId;
import pro.deta.orion.agent.server.AgentSessionServer;
import pro.deta.orion.agent.server.auth.HttpTestConnectionContext;
import pro.deta.orion.agent.server.connection.AgentControlHandler;
import pro.deta.orion.agent.server.registry.FileSystemSessionRegistry;
import pro.deta.orion.agentd.core.AgentControlService;
import pro.deta.orion.agentd.core.AgentHandshake;
import pro.deta.orion.agentd.core.AgentLaunchContext;
import pro.deta.orion.agentd.core.LaunchPermit;
import pro.deta.orion.agentd.session.ChildState;
import pro.deta.orion.agentd.session.ControlEndpoint;
import pro.deta.orion.agentd.session.HostObservation;
import pro.deta.orion.agentd.session.JournalObservation;
import pro.deta.orion.agentd.session.SessionDiscovery;
import pro.deta.orion.agentd.session.SessionManifest;
import pro.deta.orion.agentd.session.SessionRegistry;
import pro.deta.orion.agentd.transport.JettyHttp2Transport;
import pro.deta.orion.storage.InMemoryBlobStorage;
import pro.deta.orion.keymaterial.KeyMaterialAlgorithm;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.keymaterial.KeyMaterialOptions;
import pro.deta.orion.keymaterial.KeyMaterialPurpose;
import pro.deta.orion.keymaterial.OrionKeyMaterial;
import pro.deta.orion.keymaterial.TlsMaterialConfiguration;
import pro.deta.orion.keymaterial.TlsClientAuthentication;
import pro.deta.orion.schema.acl.AccessControl;
import pro.deta.orion.bootstrap.config.HttpTransportConfig;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.OrionHttpsConfiguration;
import pro.deta.orion.keymaterial.KeyMaterialId;
import pro.deta.orion.util.NetworkUtils;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.security.auth.x500.X500Principal;
import pro.deta.orion.test.integration.TestConfiguration;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.BindException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JettyHTTPServerIT {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    private static final AgentProtocolCodec AGENT_CODEC =
            new AgentProtocolCodec(AgentProtocolLimits.defaults());
    private static final int HTTPS_START_ATTEMPTS = 3;
    private static final KeyMaterialId SIGNING = new KeyMaterialId("server-signing-v1", 1);
    private static final KeyMaterialId IDENTITY = new KeyMaterialId("https-identity-v1", 1);
    private static final KeyMaterialId SERVER_ROOT = new KeyMaterialId("server-root-v1", 1);
    private static final KeyMaterialId CLIENT_ROOT = new KeyMaterialId("client-root-v1", 1);
    private static final SharedMaterial SHARED_MATERIAL = sharedMaterial();

    @TempDir
    Path agentServerRoot;

    @Test
    void realAgentdReconnectsToRestartedServerAndReportsOfflineDiscovery() throws Exception {
        AgentLabel agentLabel = new AgentLabel("live-agent");
        AgentInstanceId instanceId = new AgentInstanceId(UUID.randomUUID());
        MutableClock clock = new MutableClock(Instant.parse("2026-09-10T12:00:00Z"));
        AgentSessionServer agentServer =
                AgentSessionServer.withPolicy(agentServerRoot, clock, Duration.ofSeconds(30));
        Path localSessions = Files.createDirectories(agentServerRoot.resolve("agent/sessions"));
        SessionRegistry localRegistry = new SessionRegistry();
        SessionDiscovery discovery = discovery(localSessions, localRegistry);
        Files.createDirectory(localSessions.resolve("live-session"));
        discovery.reconcile();
        ObservedAgentControlHandler observed = new ObservedAgentControlHandler(agentServer);

        try (MaterialFixture material = material(testRuntime)) {
            agentServer.onStart();
            agentServer.registerAgent(agentLabel, "Live worker");
            JettyHTTPServer firstServer = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    new AgentControlRoute(observed));
            try {
                URI endpoint = URI.create(firstServer.relativiseHttps("").toString());
                var control = agentServer.provisioningControl(
                        agentLabel, endpoint, "/var/lib/orion/agent", 1024 * 1024, "1.0.0", false);
                try (var attempt = control.nextAttempt()) {
                    byte[] permit = Base64.getUrlDecoder().decode(attempt.permit().copyBytes());
                    AgentLaunchContext context = new AgentLaunchContext(
                            agentLabel,
                            attempt.request().generation(),
                            attempt.request().launchId(),
                            instanceId,
                            new LaunchPermit(permit));
                    JettyHttp2Transport transport = new JettyHttp2Transport(
                            endpoint, agentdTls(material.serverCertificate()),
                            AgentProtocolLimits.defaults(), 8, 8);
                    try (AgentControlService service = new AgentControlService(
                            transport,
                            AGENT_CODEC,
                            new AgentHandshake(),
                            context,
                            "1.0.0",
                            new MachineInfo("worker-1", "linux", "aarch64"),
                            Map.of(),
                            localRegistry)) {
                        service.start();
                        AgentLaunchId launchId = attempt.request().launchId();
                        assertThat(control.awaitOnline(launchId, Duration.ofSeconds(5))).isTrue();

                        clock.advance(Duration.ofSeconds(31));
                        assertThat(control.awaitOnline(launchId, Duration.ZERO)).isFalse();
                        assertThat(control.awaitOnline(launchId, Duration.ofSeconds(15))).isTrue();

                        int port = firstServer.boundHttpsPort();
                        firstServer.onStop();
                        agentServer.onStop();
                        Files.createDirectory(localSessions.resolve("offline-session"));
                        discovery.reconcile();

                        agentServer.onStart();
                        JettyHTTPServer restarted = startHttps(
                                material,
                                false,
                                OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                                List.of(),
                                () -> port,
                                new AgentControlRoute(observed));
                        try {
                            var restartedControl = agentServer.provisioningControl(
                                    agentLabel, endpoint, "/var/lib/orion/agent", 1024 * 1024, "1.0.0", false);
                            assertThat(restartedControl.awaitOnline(launchId, Duration.ofSeconds(10))).isTrue();
                            observed.awaitSessionList("live-session", "offline-session");

                            try (var replacement = restartedControl.nextAttempt()) {
                                assertThat(restartedControl.awaitOnline(launchId, Duration.ZERO)).isTrue();
                            }
                        } finally {
                            restarted.onStop();
                        }
                    }
                }
            } finally {
                firstServer.onStop();
                agentServer.onStop();
            }
        }

        try (FileSystemSessionRegistry sessions =
                     new FileSystemSessionRegistry(agentServerRoot.resolve("sessions"))) {
            assertThat(sessions.ownedBy(agentLabel))
                    .extracting(record -> record.descriptor().sessionId().value())
                    .containsExactly("live-session", "offline-session");
        }
    }

    @Test
    void negotiatesTheHttp11WireProtocolAlongsideHttp2() throws Exception {
        try (MaterialFixture material = material(testRuntime)) {
            JettyHTTPServer server = startHttps(material, false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED, List.of(), new OkRoute());
            SslContextFactory.Client tls = agentdTls(material.serverCertificate());
            tls.start();
            try (var socket = (javax.net.ssl.SSLSocket) tls.getSslContext().getSocketFactory()
                    .createSocket("localhost", server.boundHttpsPort())) {
                socket.setSoTimeout(5_000);
                var parameters = socket.getSSLParameters();
                parameters.setApplicationProtocols(new String[]{"http/1.1"});
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
                socket.startHandshake();
                assertThat(socket.getApplicationProtocol()).isEqualTo("http/1.1");
                socket.getOutputStream().write("GET /ok HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                assertThat(new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                        .startsWith("HTTP/1.1 200");
            } finally {
                tls.stop();
                server.onStop();
            }
        }
    }

    @Test
    void rejectsReplicationBeforeControlHandshakeOnTheMainConnection() throws Exception {
        try (MaterialFixture material = material(testRuntime)) {
            JettyHTTPServer server = startHttps(material, false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED, List.of(),
                    new AgentControlRoute(connection -> new AgentControlHandler.Session() {
                        public void onMessage(AgentMessage message) { }
                        public void onClosed(Throwable failure) { }
                    }));
            try (TestAgentClient client = agentClient(server, material.serverCertificate())) {
                client.connect();
                CompletableFuture<Integer> status = new CompletableFuture<>();
                MetaData.Request request = new MetaData.Request("POST",
                        HttpURI.from(client.endpoint.resolve("/agent/session/pre-handshake")),
                        HttpVersion.HTTP_2, HttpFields.EMPTY);
                client.stream.getSession().newStream(new HeadersFrame(request, null, false),
                        new Stream.Listener() {
                            @Override
                            public void onHeaders(Stream stream, HeadersFrame frame) {
                                status.complete(((MetaData.Response) frame.getMetaData()).getStatus());
                            }
                        }).get(5, TimeUnit.SECONDS);
                assertThat(status.get(5, TimeUnit.SECONDS)).isEqualTo(401);
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void servesMaterialBackedHttpsWithoutRootInTheServerChain() throws Exception {
        try (MaterialFixture material = material(testRuntime)) {
            JettyHTTPServer server = startHttps(
                    material,
                    true,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    new OkRoute());

            try {
                try (var http = closeable(
                        (HttpURLConnection) server.relativiseHttp("/ok").openConnection())) {
                    assertThat(http.value().getResponseCode()).isEqualTo(HttpURLConnection.HTTP_OK);
                }

                try (var https = closeable(httpsConnection(server, clientContext(null, null)))) {
                    assertThat(https.value().getResponseCode()).isEqualTo(HttpURLConnection.HTTP_OK);
                    assertThat(https.value().getServerCertificates())
                            .extracting(Certificate::getPublicKey)
                            .containsExactly(material.serverCertificate().getPublicKey());
                }
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void appliesDisabledWantAndRequiredClientAuthenticationWithRoleSeparatedRoots() throws Exception {
        try (MaterialFixture material = material(testRuntime)) {
            SSLContext anonymous = clientContext(null, null);
            SSLContext trusted = clientContext(material.trustedClientKey(), material.trustedClientCertificate());
            SSLContext serverIssuerClient = clientContext(
                    material.serverIssuerClientKey(), material.serverIssuerClientCertificate());

            assertHttpsSucceeds(material, OrionHttpsConfiguration.ClientAuthentication.DISABLED, List.of(), anonymous);
            assertHttpsSucceeds(material, OrionHttpsConfiguration.ClientAuthentication.WANT, List.of(CLIENT_ROOT), anonymous);
            assertHttpsSucceeds(material, OrionHttpsConfiguration.ClientAuthentication.WANT, List.of(CLIENT_ROOT), trusted);
            assertHttpsFails(material, OrionHttpsConfiguration.ClientAuthentication.REQUIRED, List.of(CLIENT_ROOT), anonymous);
            assertHttpsSucceeds(
                    material,
                    OrionHttpsConfiguration.ClientAuthentication.REQUIRED,
                    List.of(CLIENT_ROOT),
                    trusted);
            assertHttpsFails(
                    material,
                    OrionHttpsConfiguration.ClientAuthentication.REQUIRED,
                    List.of(CLIENT_ROOT),
                    serverIssuerClient);
            assertHttpsSucceeds(
                    material,
                    OrionHttpsConfiguration.ClientAuthentication.REQUIRED,
                    List.of(CLIENT_ROOT, SERVER_ROOT),
                    serverIssuerClient);
        }
    }

    @Test
    void failsHttpsStartupForStorageOnlyIdentity() throws Exception {
        try (OrionKeyMaterial owner = owner(testRuntime.pkcs12Store("test-password".toCharArray()))) {
            try (KeyMaterialOperation modification = owner.open(new VcRevision.Stored(owner.revision()))) {
                modification.material(("https-identity-v1"), Set.of((KeyMaterialPurpose.TLS_IDENTITY)), KeyMaterialAlgorithm.RSA)
                        .generate(2048);
                modification.commit(VcChangeDescription.EMPTY);
            }
            JettyHTTPServer server = server(
                    httpConfiguration(false),
                    desiredState(testRuntime, Optional.of(new OrionHttpsConfiguration(true, "localhost",
                            NetworkUtils.findAvailablePort(), null, Optional.of(IDENTITY), Optional.empty(),
                            OrionHttpsConfiguration.ClientAuthentication.DISABLED, List.of(), Optional.empty()))),
                    owner,
                    new OkRoute());

            assertThatThrownBy(server::onStart)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot start Jetty HTTP server");
            assertThat(server.isRunning()).isFalse();
        }
    }

    @Test
    void retriesHttpsFixtureAfterBindCollision() throws Exception {
        AtomicInteger selections = new AtomicInteger();
        try (MaterialFixture material = material(testRuntime);
             ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            JettyHTTPServer server = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    () -> selections.getAndIncrement() == 0
                            ? occupied.getLocalPort()
                            : NetworkUtils.findAvailablePort(),
                    new OkRoute());

            try {
                assertThat(selections).hasValue(2);
                try (var connection = closeable(httpsConnection(server, clientContext(null, null)))) {
                    assertThat(connection.value().getResponseCode()).isEqualTo(HttpURLConnection.HTTP_OK);
                }
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void failsStartupWhenHttpPortIsAlreadyInUse() throws Exception {
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            BootstrapConfiguration bootstrap = httpConfiguration(false);
            bootstrap.getTransport().setHttp(new HttpTransportConfig("127.0.0.1", occupied.getLocalPort()));
            JettyHTTPServer server = server(
                    bootstrap, desiredStateWithoutHttps(testRuntime), new OrionKeyMaterial(), new OkRoute());

            assertThatThrownBy(server::onStart)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Cannot start Jetty HTTP server");
            assertThat(server.isRunning()).isFalse();
        }
    }

    @Test
    void appliesConfiguredHttpBacklog() {
        BootstrapConfiguration bootstrap = httpConfiguration(true);
        bootstrap.getTransport().getHttp().setBacklog(37);
        JettyHTTPServer server = server(
                bootstrap, desiredStateWithoutHttps(testRuntime), new OrionKeyMaterial(), new OkRoute());
        server.onStart();

        try {
            assertThat(server.getJettyServer().get().getConnectors()).hasSize(1);
            ServerConnector connector =
                    (ServerConnector) server.getJettyServer().get().getConnectors()[0];
            assertThat(connector.getAcceptQueueSize()).isEqualTo(37);
        } finally {
            server.onStop();
        }
    }

    @Test
    void stopClearsServerReferenceAfterGracefulShutdownTimeout() throws Exception {
        BootstrapConfiguration bootstrap = httpConfiguration(true);
        BlockingRoute route = new BlockingRoute();
        JettyHTTPServer server = server(
                bootstrap, desiredStateWithoutHttps(testRuntime), new OrionKeyMaterial(), route);
        ExecutorService clientExecutor = Executors.newSingleThreadExecutor();
        server.onStart();

        URL blockUrl = server.relativiseHttp("/block");
        Future<?> clientRequest = clientExecutor.submit(() -> request(blockUrl));
        assertThat(route.awaitStarted()).isTrue();

        try {
            server.onStop();
            assertThat(server.getJettyServer().get()).isNull();
            assertThat(server.isRunning()).isFalse();
        } finally {
            route.release();
            clientRequest.cancel(true);
            clientExecutor.shutdownNow();
        }
    }

    @Test
    void compressesApplicationJavaScriptResponses() throws Exception {
        JettyHTTPServer server = server(
                httpConfiguration(true),
                desiredStateWithoutHttps(testRuntime),
                new OrionKeyMaterial(),
                new JavascriptRoute());
        server.onStart();

        try {
            URL url = new URL("http://127.0.0.1:" + server.boundHttpPort() + "/app.js");
            try (var connection = closeable((HttpURLConnection) url.openConnection())) {
                connection.value().setRequestProperty("Accept-Encoding", "gzip");
                assertThat(connection.value().getResponseCode()).isEqualTo(HttpURLConnection.HTTP_OK);
                assertThat(connection.value().getHeaderField("Content-Encoding")).isEqualTo("gzip");
                try (var response = connection.value().getInputStream()) {
                    assertThat(response.readAllBytes()).startsWith((byte) 0x1f, (byte) 0x8b);
                }
            }
        } finally {
            server.onStop();
        }
    }

    @Test
    void servesBidirectionalAgentControlOverHttp2BeforeRequestBodyArrives() throws Exception {
        List<AgentMessage> received = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> handshakeCompleted = new CompletableFuture<>();
        AgentMessage firstReply = new AgentMessage.RequestSessionList();
        AgentMessage secondReply = new AgentMessage.SessionSync(new SessionId("reply"), Optional.empty());
        AgentControlHandler handler = connection -> {
            return new AgentControlHandler.Session() {
                @Override
                public void onMessage(AgentMessage message) {
                    received.add(message);
                    if (received.size() == 2) {
                        connection.send(firstReply);
                        connection.send(secondReply).thenRun(() -> {
                            connection.handshakeComplete(HttpTestConnectionContext.forConnection(connection));
                            handshakeCompleted.complete(null);
                        });
                    } else if (received.size() == 3) {
                        connection.send(firstReply);
                    }
                }

                @Override
                public void onClosed(Throwable failure) {
                }
            };
        };
        try (MaterialFixture material = material(testRuntime)) {
            AgentControlRoute control = new AgentControlRoute(
                    handler, AgentProtocolLimits.defaults(), Duration.ofMillis(200));
            JettyHTTPServer server = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    control,
                    new OkRoute());
            try (TestAgentClient client = agentClient(server, material.serverCertificate())) {
                byte[] first = AGENT_CODEC.encode(new AgentMessage.RequestSessionList());
                byte[] second = AGENT_CODEC.encode(
                        new AgentMessage.SessionSync(new SessionId("incoming"), Optional.empty()));
                client.connect();

                byte[] input = concatenate(first, second);
                client.send(new byte[]{0x01});
                client.send(java.util.Arrays.copyOfRange(input, 0, 1));
                client.send(java.util.Arrays.copyOfRange(input, 1, input.length));
                awaitMessages(received, 2);
                assertThat(received).containsExactly(
                        new AgentMessage.RequestSessionList(),
                        new AgentMessage.SessionSync(new SessionId("incoming"), Optional.empty()));
                assertThat(client.replies.poll(5, TimeUnit.SECONDS)).isEqualTo(firstReply);
                assertThat(client.replies.poll(5, TimeUnit.SECONDS)).isEqualTo(secondReply);
                handshakeCompleted.get(5, TimeUnit.SECONDS);

                Thread.sleep(400);
                client.send(first);
                awaitMessages(received, 3);
                assertThat(client.replies.poll(5, TimeUnit.SECONDS)).isEqualTo(firstReply);
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void rejectsMalformedControlInputAfterSuccessfulHeaders() throws Exception {
        try (MaterialFixture material = material(testRuntime)) {
            CompletableFuture<Throwable> closed = new CompletableFuture<>();
            AgentControlHandler handler = connection -> new AgentControlHandler.Session() {
                @Override
                public void onMessage(AgentMessage message) {
                }

                @Override
                public void onClosed(Throwable failure) {
                    closed.complete(failure);
                }
            };
            JettyHTTPServer malformedServer = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    new AgentControlRoute(handler, AgentProtocolLimits.defaults(), Duration.ofSeconds(5)));
            try (TestAgentClient client = agentClient(malformedServer, material.serverCertificate())) {
                client.connect();
                client.send(new byte[]{(byte) 0xff});
                assertThat(closed.get(5, TimeUnit.SECONDS)).isNotNull();
            } finally {
                malformedServer.onStop();
            }
        }
    }

    @Test
    void timesOutQuietControlWithoutBlockingHttp1Route() throws Exception {
        CompletableFuture<Throwable> closed = new CompletableFuture<>();
        AgentControlHandler handler = connection -> new AgentControlHandler.Session() {
            @Override
            public void onMessage(AgentMessage message) {
            }

            @Override
            public void onClosed(Throwable failure) {
                closed.complete(failure);
            }
        };
        try (MaterialFixture material = material(testRuntime)) {
            AgentControlRoute control = new AgentControlRoute(
                    handler, AgentProtocolLimits.defaults(), Duration.ofMillis(200));
            JettyHTTPServer server = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    control,
                    new OkRoute());
            try (TestAgentClient client = agentClient(server, material.serverCertificate())) {
                client.connect();
                try (var ordinary = closeable(httpsConnection(server, clientContext(null, null)))) {
                    assertThat(ordinary.value().getResponseCode()).isEqualTo(200);
                    try (var response = ordinary.value().getInputStream()) {
                        assertThat(new String(response.readAllBytes(), StandardCharsets.UTF_8))
                                .isEqualTo("OK");
                    }
                }
                assertThat(closed.get(5, TimeUnit.SECONDS))
                        .hasMessageContaining("timed out");
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void rejectsOversizeAndInvalidTransportRequests() throws Exception {
        CompletableFuture<Throwable> closed = new CompletableFuture<>();
        AgentControlHandler handler = connection -> new AgentControlHandler.Session() {
            @Override
            public void onMessage(AgentMessage message) {
            }

            @Override
            public void onClosed(Throwable failure) {
                closed.complete(failure);
            }
        };
        try (MaterialFixture material = material(testRuntime)) {
            AgentControlRoute control = new AgentControlRoute(
                    handler, AgentProtocolLimits.defaults().withMaxMessageBytes(8), Duration.ofSeconds(5));
            JettyHTTPServer server = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    control);
            try (TestAgentClient client = agentClient(server, material.serverCertificate())) {
                client.connect();
                client.send(new byte[]{0x58, 0x20, 0, 0, 0, 0, 0, 0, 0});
                assertThat(closed.get(5, TimeUnit.SECONDS)).isNotNull();
                client.terminal.get(5, TimeUnit.SECONDS);

                HttpsURLConnection getConnection = (HttpsURLConnection) server.relativiseHttps(AgentControlRoute.PATH)
                        .openConnection();
                getConnection.setSSLSocketFactory(clientContext(null, null).getSocketFactory());
                getConnection.setHostnameVerifier((hostname, session) -> true);
                try (var get = closeable(getConnection)) {
                    assertThat(get.value().getResponseCode()).isEqualTo(405);
                }

                HttpsURLConnection postConnection = (HttpsURLConnection) server.relativiseHttps(AgentControlRoute.PATH)
                        .openConnection();
                postConnection.setSSLSocketFactory(clientContext(null, null).getSocketFactory());
                postConnection.setHostnameVerifier((hostname, session) -> true);
                postConnection.setRequestMethod("POST");
                postConnection.setDoOutput(true);
                try (var post = closeable(postConnection)) {
                    post.value().getOutputStream().close();
                    assertThat(post.value().getResponseCode()).isEqualTo(505);
                }
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void abortsBlockedOutputAndSettlesPendingSends() throws Exception {
        List<CompletableFuture<Void>> sends = new CopyOnWriteArrayList<>();
        CompletableFuture<Void> sendsReady = new CompletableFuture<>();
        CompletableFuture<Throwable> closed = new CompletableFuture<>();
        AgentControlHandler handler = connection -> new AgentControlHandler.Session() {
            @Override
            public void onMessage(AgentMessage message) {
                for (int i = 0; i < 65; i++) {
                    sends.add(connection.send(new AgentMessage.RequestSessionList()).toCompletableFuture());
                }
                sendsReady.complete(null);
            }

            @Override
            public void onClosed(Throwable failure) {
                closed.complete(failure);
            }
        };
        try (MaterialFixture material = material(testRuntime)) {
            AgentControlRoute control = new AgentControlRoute(
                    handler, AgentProtocolLimits.defaults(), Duration.ofMillis(300));
            JettyHTTPServer server = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    control);
            try (TestAgentClient client = agentClient(server, material.serverCertificate(), false, 1)) {
                client.connect();
                client.send(AGENT_CODEC.encode(new AgentMessage.RequestSessionList()));
                sendsReady.get(5, TimeUnit.SECONDS);
                assertThat(sends).hasSize(65);
                assertThat(sends.getFirst()).isNotDone();
                assertThat(sends.getLast()).isCompletedExceptionally();
                assertThat(closed).isNotDone();

                assertThat(closed.get(5, TimeUnit.SECONDS)).hasMessageContaining("timed out");
                client.terminal.get(5, TimeUnit.SECONDS);
                awaitSettled(sends);
                assertThat(sends).allMatch(CompletableFuture::isDone);
            } finally {
                server.onStop();
            }
        }
    }

    @Test
    void cleansUpPeerResetAndServerShutdownAcrossSlowStreams() throws Exception {
        record StreamObservation(
                List<CompletableFuture<Void>> sends,
                CompletableFuture<Void> admitted,
                CompletableFuture<Void> closed) {
        }
        LinkedBlockingQueue<StreamObservation> opened = new LinkedBlockingQueue<>();
        AgentControlHandler handler = connection -> {
            List<CompletableFuture<Void>> sends = new CopyOnWriteArrayList<>();
            for (int i = 0; i < 65; i++) {
                sends.add(connection.send(new AgentMessage.RequestSessionList()).toCompletableFuture());
            }
            CompletableFuture<Void> admitted = new CompletableFuture<>();
            CompletableFuture<Void> closed = new CompletableFuture<>();
            opened.add(new StreamObservation(sends, admitted, closed));
            return new AgentControlHandler.Session() {
                @Override
                public void onMessage(AgentMessage message) {
                    connection.handshakeComplete(HttpTestConnectionContext.forConnection(connection));
                    admitted.complete(null);
                }

                @Override
                public void onClosed(Throwable failure) {
                    closed.complete(null);
                }
            };
        };
        try (MaterialFixture material = material(testRuntime)) {
            AgentControlRoute control = new AgentControlRoute(
                    handler, AgentProtocolLimits.defaults(), Duration.ofSeconds(30));
            JettyHTTPServer server = startHttps(
                    material,
                    false,
                    OrionHttpsConfiguration.ClientAuthentication.DISABLED,
                    List.of(),
                    control,
                    new OkRoute());
            List<TestAgentClient> clients = new ArrayList<>();
            List<StreamObservation> streams = new ArrayList<>();
            try {
                for (int i = 0; i < 6; i++) {
                    TestAgentClient client = agentClient(server, material.serverCertificate(), false, 1);
                    client.connect();
                    clients.add(client);
                    StreamObservation stream = opened.poll(5, TimeUnit.SECONDS);
                    assertThat(stream).isNotNull();
                    streams.add(stream);
                    client.send(AGENT_CODEC.encode(new AgentMessage.RequestSessionList()));
                    stream.admitted().get(5, TimeUnit.SECONDS);
                    assertThat(stream.sends()).hasSize(65);
                    assertThat(stream.sends().getFirst()).isNotDone();
                    assertThat(stream.sends().getLast()).isCompletedExceptionally();
                }
                try (var ordinary = closeable(httpsConnection(server, clientContext(null, null)))) {
                    assertThat(ordinary.value().getResponseCode()).isEqualTo(200);
                }

                clients.getFirst().reset();
                streams.getFirst().closed().get(5, TimeUnit.SECONDS);
                awaitSettled(streams.getFirst().sends());
                server.onStop();
                for (int i = 1; i < clients.size(); i++) {
                    streams.get(i).closed().get(5, TimeUnit.SECONDS);
                    awaitSettled(streams.get(i).sends());
                    clients.get(i).terminal.get(5, TimeUnit.SECONDS);
                }
            } finally {
                server.onStop();
                for (TestAgentClient client : clients) {
                    client.close();
                }
            }
        }
    }

    static TestAgentClient agentClient(JettyHTTPServer server, X509Certificate certificate)
            throws Exception {
        return agentClient(server, certificate, true, 65_535);
    }

    static TestAgentClient agentClient(
            JettyHTTPServer server, X509Certificate certificate, boolean demandData, int receiveWindow)
            throws Exception {
        if (server.boundHttpsPort() == 0) {
            return new TestAgentClient(URI.create(server.relativiseHttp("").toString()), null,
                    demandData, receiveWindow);
        }
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, new char[0]);
        trust.setCertificateEntry("server", certificate);
        SslContextFactory.Client tls = new SslContextFactory.Client();
        tls.setTrustStore(trust);
        return new TestAgentClient(URI.create(server.relativiseHttps("").toString()), tls, demandData, receiveWindow);
    }

    static SslContextFactory.Client agentdTls(X509Certificate certificate) throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, new char[0]);
        trust.setCertificateEntry("server", certificate);
        SslContextFactory.Client tls = new SslContextFactory.Client();
        tls.setTrustStore(trust);
        return tls;
    }

    private static SessionDiscovery discovery(Path sessionsDirectory, SessionRegistry registry) {
        return new SessionDiscovery(
                sessionsDirectory,
                directory -> sessionManifest(directory.getFileName().toString(), directory),
                (directory, manifest) -> HostObservation.live(ChildState.LIVE),
                directory -> JournalObservation.READABLE,
                registry);
    }

    private static SessionManifest sessionManifest(String sessionId, Path directory) {
        return new SessionManifest(
                1,
                1,
                1,
                sessionId,
                1,
                2,
                List.of("sh"),
                "/workspace",
                42,
                OptionalLong.of(43),
                80,
                24,
                80,
                24,
                "xterm-256color",
                new SessionManifest.Sandbox(false, "none", "fail", List.of(), List.of()),
                new ControlEndpoint(
                        ControlEndpoint.Transport.UNIX_DOMAIN_SOCKET,
                        "control.sock",
                        directory.resolve("control.sock")));
    }

    private static AgentMessage.Hello hello(
            AgentLabel agentLabel,
            AgentGeneration generation,
            AgentLaunchId launchId,
            AgentInstanceId instanceId,
            AgentAuthentication.Kind authenticationKind,
            byte[] credential) {
        return new AgentMessage.Hello(
                AgentProtocolVersion.CURRENT,
                JournalFormatVersion.CURRENT,
                agentLabel,
                instanceId,
                "1.0.0",
                new MachineInfo("worker-1", "linux", "aarch64"),
                Map.of(),
                Optional.of(new AgentAuthentication(
                        generation,
                        launchId,
                        authenticationKind,
                        ProtocolBytes.copyOf(credential))));
    }

    private static void assertAuthenticated(TestAgentClient client) throws InterruptedException {
        assertThat(client.replies.poll(5, TimeUnit.SECONDS)).isInstanceOf(AgentMessage.Welcome.class);
        assertThat(client.replies.poll(5, TimeUnit.SECONDS)).isEqualTo(new AgentMessage.RequestSessionList());
    }

    private static byte[] concatenate(byte[]... items) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        for (byte[] item : items) {
            output.write(item);
        }
        return output.toByteArray();
    }

    private static void awaitMessages(List<AgentMessage> messages, int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (messages.size() < count && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(messages).hasSize(count);
    }

    private static void awaitSettled(List<CompletableFuture<Void>> futures) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (futures.stream().anyMatch(future -> !future.isDone()) && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(futures).allMatch(CompletableFuture::isDone);
    }

    private void assertHttpsSucceeds(
            MaterialFixture material,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots,
            SSLContext clientContext) throws Exception {
        JettyHTTPServer server = startHttps(material, mode, clientRoots);
        try {
            try (var connection = closeable(httpsConnection(server, clientContext))) {
                assertThat(connection.value().getResponseCode()).isEqualTo(HttpURLConnection.HTTP_OK);
            }
        } finally {
            server.onStop();
        }
    }

    private void assertHttpsFails(
            MaterialFixture material,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots,
            SSLContext clientContext) throws Exception {
        JettyHTTPServer server = startHttps(material, mode, clientRoots);
        try {
            try (var connection = closeable(httpsConnection(server, clientContext))) {
                assertThatThrownBy(connection.value()::getResponseCode)
                        .isInstanceOf(IOException.class);
            }
        } finally {
            server.onStop();
        }
    }

    private JettyHTTPServer startHttps(
            MaterialFixture material,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots) throws IOException {
        return startHttps(material, false, mode, clientRoots, new OkRoute());
    }

    private JettyHTTPServer startHttps(
            MaterialFixture material,
            boolean httpEnabled,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots,
            OrionHttpRoute... routes) throws IOException {
        return startHttps(
                material,
                httpEnabled,
                mode,
                clientRoots,
                NetworkUtils::findAvailablePort,
                routes);
    }

    private JettyHTTPServer startHttps(
            MaterialFixture material,
            boolean httpEnabled,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots,
            HttpsPortSupplier portSupplier,
            OrionHttpRoute... routes) throws IOException {
        int attempts = 0;
        while (true) {
            JettyHTTPServer server = server(
                    httpConfiguration(httpEnabled),
                    desiredState(testRuntime, mode, clientRoots, portSupplier.next()),
                    material.owner(),
                    routes);
            try {
                server.onStart();
                return server;
            } catch (IllegalStateException failure) {
                attempts++;
                if (!causedByBindException(failure) || attempts >= HTTPS_START_ATTEMPTS) {
                    throw failure;
                }
            }
        }
    }

    private static boolean causedByBindException(Throwable failure) {
        Throwable cause = failure;
        while (cause != null) {
            if (cause instanceof BindException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static HttpsURLConnection httpsConnection(JettyHTTPServer server, SSLContext context)
            throws IOException {
        HttpsURLConnection connection = (HttpsURLConnection) server.relativiseHttps("/ok").openConnection();
        connection.setSSLSocketFactory(context.getSocketFactory());
        connection.setHostnameVerifier((hostname, session) -> true);
        connection.setConnectTimeout(2_000);
        connection.setReadTimeout(2_000);
        return connection;
    }

    private static <T extends HttpURLConnection> CloseableHttpConnection<T> closeable(T connection) {
        connection.setRequestProperty("Connection", "close");
        return new CloseableHttpConnection<>(connection);
    }

    private static SSLContext clientContext(KeyPair keyPair, X509Certificate certificate) throws Exception {
        javax.net.ssl.KeyManager[] keyManagers = null;
        if (keyPair != null) {
            char[] password = "client-password".toCharArray();
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            keyStore.load(null, password);
            keyStore.setKeyEntry("client", keyPair.getPrivate(), password, new Certificate[]{certificate});
            KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(keyStore, password);
            keyManagers = factory.getKeyManagers();
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(
                keyManagers,
                new TrustManager[]{TrustAllX509TrustManager.INSTANCE},
                new java.security.SecureRandom());
        return context;
    }

    static MaterialFixture material(pro.deta.orion.test.util.OrionTestRuntime runtime) throws Exception {
        InMemoryBlobStorage store =
                new InMemoryBlobStorage(SHARED_MATERIAL.snapshot(), false, runtime.events());
        OrionKeyMaterial owner = owner(store);
        return new MaterialFixture(
                owner,
                SHARED_MATERIAL.serverCertificate(),
                SHARED_MATERIAL.trustedClientKey(),
                SHARED_MATERIAL.trustedClientCertificate(),
                SHARED_MATERIAL.serverIssuerClientKey(),
                SHARED_MATERIAL.serverIssuerClientCertificate());
    }

    private static SharedMaterial sharedMaterial() {
        try (pro.deta.orion.test.util.OrionTestRuntime runtime =
                new pro.deta.orion.test.util.OrionTestRuntime()) {
            InMemoryBlobStorage store = runtime.pkcs12Store("test-password".toCharArray());
            try (OrionKeyMaterial owner = owner(store)) {
                TestCertificateChain.Authority serverRoot = TestCertificateChain.root("Server Root");
                TestCertificateChain.Authority clientRoot = TestCertificateChain.root("Client Root");
                try (KeyMaterialOperation modification = owner.open(new VcRevision.Stored(owner.revision()))) {
                    modification.material(("https-identity-v1"), Set.of((KeyMaterialPurpose.TLS_IDENTITY)), KeyMaterialAlgorithm.RSA)
                            .generate(2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
                KeyPair identityKey = owner.read(IDENTITY).keyPair();
                TlsMaterialConfiguration clientProvisioning = new TlsMaterialConfiguration(
                        IDENTITY, Optional.of(CLIENT_ROOT), List.of(), TlsClientAuthentication.DISABLED);
                owner.certificateIdentity(clientProvisioning).installCertificateChain(
                        List.of(TestCertificateChain.leaf("localhost", identityKey, clientRoot)),
                        Optional.of(clientRoot.certificate()));
                X509Certificate serverCertificate = TestCertificateChain.leaf(
                        "localhost", identityKey, serverRoot);
                KeyMaterialOperation modification = owner.open(new VcRevision.Stored(owner.revision()));
                KeyMaterialId identityId;
                try {
                    modification.material(("server-root-v1"), Set.of(KeyMaterialPurpose.TRUST_ANCHOR), KeyMaterialAlgorithm.RSA)
                            .trustedCertificate(serverRoot.certificate());
                    identityId = modification.material(IDENTITY).certificateChain(List.of(serverCertificate),
                            Optional.of(SERVER_ROOT));
                    modification.commit(VcChangeDescription.EMPTY);
                } finally {
                    modification.close();
                }
                KeyPair trustedClientKey = TestCertificateChain.keyPair();
                KeyPair serverIssuerClientKey = TestCertificateChain.keyPair();
                return new SharedMaterial(
                        identityId, store.readBytes(new VcRevision.Latest()),
                        serverCertificate,
                        trustedClientKey,
                        TestCertificateChain.leaf("trusted-client", trustedClientKey, clientRoot),
                        serverIssuerClientKey,
                        TestCertificateChain.leaf("server-issuer-client", serverIssuerClientKey, serverRoot));
            }
        } catch (Exception failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static OrionKeyMaterial owner(InMemoryBlobStorage store) throws Exception {
        OrionKeyMaterial material = OrionKeyMaterial.open(new KeyMaterialRepository(
                store,
                new KeyMaterialCodec(KeyMaterialOptions.pkcs12("test-password".toCharArray())),
                new OrionEventManager()));
        try {
            if (!material.contains(SIGNING)) {
                try (KeyMaterialOperation modification = material.open(new VcRevision.Stored(material.revision()))) {
                    modification.material(("server-signing-v1"), Set.of((KeyMaterialPurpose.SERVER_SIGNING)), KeyMaterialAlgorithm.RSA)
                            .generate(2048);
                    modification.commit(VcChangeDescription.EMPTY);
                }
            }
            return material;
        } catch (Exception failure) {
            material.close();
            throw failure;
        }
    }

    static TestConfiguration desiredState(
            pro.deta.orion.test.util.OrionTestRuntime testRuntime,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots) throws IOException {
        return desiredState(testRuntime, mode, clientRoots, NetworkUtils.findAvailablePort());
    }

    static TestConfiguration desiredState(
            pro.deta.orion.test.util.OrionTestRuntime testRuntime,
            OrionHttpsConfiguration.ClientAuthentication mode,
            List<KeyMaterialId> clientRoots,
            int port) {
        List<KeyMaterialId> references = new java.util.ArrayList<>();
        for (KeyMaterialId root : clientRoots) {
            references.add(new KeyMaterialId(root.alias(), root.version()));
        }
        OrionHttpsConfiguration https = new OrionHttpsConfiguration(
                true,
                "localhost",
                port,
                null,
                Optional.of(SHARED_MATERIAL.identityId()),
                Optional.of(new KeyMaterialId(SERVER_ROOT.alias(), SERVER_ROOT.version())),
                mode,
                references,
                Optional.empty());
        return desiredState(testRuntime, Optional.of(https));
    }

    @FunctionalInterface
    private interface HttpsPortSupplier {
        int next() throws IOException;
    }

    static TestConfiguration desiredStateWithoutHttps(
            pro.deta.orion.test.util.OrionTestRuntime testRuntime) {
        return desiredState(testRuntime, Optional.empty());
    }

    static TestConfiguration desiredState(
            pro.deta.orion.test.util.OrionTestRuntime testRuntime, Optional<OrionHttpsConfiguration> https) {
        TestConfiguration desiredState = new TestConfiguration(testRuntime);
        desiredState.publish(new OrionDocument(
                new OrionDocument.SystemConfiguration(new AccessControl(), https, List.of(), List.of(), List.of(),
                List.of(), List.of()),
                List.of()), Optional.of("test-revision"));
        return desiredState;
    }

    static BootstrapConfiguration httpConfiguration(boolean enabled) {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getTransport().setHttp(new HttpTransportConfig("127.0.0.1", 0));
        configuration.getTransport().getHttp().setEnabled(enabled);
        return configuration;
    }

    private static JettyHTTPServer server(
            BootstrapConfiguration bootstrap,
            TestConfiguration desiredState,
            OrionKeyMaterial tls,
            OrionHttpRoute... routes) {
        OrionHttpRouteServlet servlet = new OrionHttpRouteServlet(
                new OrionHttpRouteRegistry(Set.of(routes)),
                new OrionHttpResponseWriter(new ObjectMapper()));
        return new JettyHTTPServer(bootstrap, desiredState.editor(), tls, servlet, null, null);
    }







    private static void request(URL url) {
        try {
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            connection.setReadTimeout(10_000);
            connection.getResponseCode();
        } catch (IOException ignored) {
        }
    }

    private static final class OkRoute extends AbstractOrionHttpRoute {
        private OkRoute() {
            super("/ok", OrionHttpRouteDefinition.Method.GET);
        }

        @Override
        protected OrionHttpResponse doGet(jakarta.servlet.http.HttpServletRequest req) {
            return OrionHttpResponse.text(HttpURLConnection.HTTP_OK, "OK");
        }
    }

    private record CloseableHttpConnection<T extends HttpURLConnection>(T value) implements AutoCloseable {
        @Override
        public void close() {
            value.disconnect();
        }
    }

    private static final class JavascriptRoute extends AbstractOrionHttpRoute {
        private JavascriptRoute() {
            super("/app.js", OrionHttpRouteDefinition.Method.GET);
        }

        @Override
        protected OrionHttpResponse doGet(jakarta.servlet.http.HttpServletRequest req) {
            String source = "export const value = 'orion';\n".repeat(100);
            return OrionHttpResponse.resource(
                    HttpURLConnection.HTTP_OK,
                    source.getBytes(StandardCharsets.UTF_8),
                    "application/javascript; charset=utf-8");
        }
    }

    private static final class BlockingRoute extends AbstractOrionHttpRoute {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        private BlockingRoute() {
            super("/block", OrionHttpRouteDefinition.Method.GET);
        }

        @Override
        protected OrionHttpResponse doGet(jakarta.servlet.http.HttpServletRequest req) {
            started.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return OrionHttpResponse.text(HttpURLConnection.HTTP_OK, "OK");
        }

        private boolean awaitStarted() throws InterruptedException {
            return started.await(5, TimeUnit.SECONDS);
        }

        private void release() {
            release.countDown();
        }
    }

    private static final class ObservedAgentControlHandler implements AgentControlHandler {
        private final AgentControlHandler delegate;
        private final List<List<String>> sessionLists = new CopyOnWriteArrayList<>();

        private ObservedAgentControlHandler(AgentControlHandler delegate) {
            this.delegate = delegate;
        }

        @Override
        public AgentControlHandler.Session open(AgentControlHandler.Connection connection) {
            AgentControlHandler.Session session = delegate.open(connection);
            return new AgentControlHandler.Session() {
                @Override
                public void onMessage(AgentMessage message) {
                    session.onMessage(message);
                    if (message instanceof AgentMessage.SessionList sessionList) {
                        List<String> ids = new ArrayList<>();
                        for (SessionDescriptor descriptor : sessionList.sessions()) {
                            ids.add(descriptor.sessionId().value());
                        }
                        sessionLists.add(List.copyOf(ids));
                    }
                }

                @Override
                public void onClosed(Throwable failure) {
                    session.onClosed(failure);
                }
            };
        }

        private void awaitSessionList(String... expected) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!containsSessionList(expected) && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(10);
            }
            assertThat(sessionLists).contains(List.of(expected));
        }

        private boolean containsSessionList(String... expected) {
            return sessionLists.contains(List.of(expected));
        }
    }

    static final class TestAgentClient implements AutoCloseable {
        final URI endpoint;
        private final SslContextFactory.Client tls;
        private final HTTP2Client client = new HTTP2Client();
        private final AgentProtocolDecoder decoder = new AgentProtocolDecoder(AgentProtocolLimits.defaults());
        final LinkedBlockingQueue<AgentMessage> replies = new LinkedBlockingQueue<>();
        private final CompletableFuture<Void> accepted = new CompletableFuture<>();
        final CompletableFuture<Void> terminal = new CompletableFuture<>();
        private final boolean demandData;
        Stream stream;

        private TestAgentClient(
                URI endpoint, SslContextFactory.Client tls, boolean demandData, int receiveWindow) {
            this.endpoint = endpoint;
            this.tls = tls;
            this.demandData = demandData;
            if (tls != null) {
                tls.setEndpointIdentificationAlgorithm("HTTPS");
            }
            client.setProtocols(List.of(tls == null ? "h2c" : "h2"));
            client.setUseALPN(tls != null);
            client.setInitialStreamRecvWindow(receiveWindow);
        }

        void connect() throws Exception {
            if (tls != null) {
                tls.start();
            }
            client.start();
            int port = endpoint.getPort() < 0 ? 443 : endpoint.getPort();
            Session session = client.connect(
                    tls,
                    new InetSocketAddress(endpoint.getHost(), port),
                    new Session.Listener() {
                        @Override
                        public void onFailure(Session session, Throwable failure, Callback callback) {
                            callback.succeeded();
                            terminal.completeExceptionally(failure);
                        }
                    }).get(5, TimeUnit.SECONDS);
            MetaData.Request request = new MetaData.Request(
                    "POST",
                    HttpURI.from(endpoint.resolve(AgentControlRoute.PATH)),
                    HttpVersion.HTTP_2,
                    HttpFields.EMPTY);
            stream = session.newStream(new HeadersFrame(request, null, false), new Stream.Listener() {
                @Override
                public void onHeaders(Stream stream, HeadersFrame frame) {
                    if (frame.getMetaData() instanceof MetaData.Response response
                            && response.getStatus() == 200 && !frame.isEndStream()) {
                        accepted.complete(null);
                        if (demandData) {
                            stream.demand();
                        }
                    } else {
                        accepted.completeExceptionally(new AssertionError("control response was not non-final 200"));
                    }
                }

                @Override
                public void onDataAvailable(Stream stream) {
                    Stream.Data data;
                    while ((data = stream.readData()) != null) {
                        try {
                            SequenceDecodeResult<AgentMessageRecord> result =
                                    decoder.accept(data.frame().getByteBuffer());
                            for (SequenceDecodeResult.Outcome<AgentMessageRecord> outcome : result.outcomes()) {
                                if (outcome instanceof SequenceDecodeResult.Decoded<AgentMessageRecord> decoded) {
                                    replies.add(decoded.value().message());
                                }
                            }
                            result.terminalIssue().ifPresent(issue -> terminal.completeExceptionally(issue.exception()));
                            if (data.frame().isEndStream()) {
                                terminal.complete(null);
                            }
                        } finally {
                            data.release();
                        }
                    }
                    if (demandData && !terminal.isDone()) {
                        stream.demand();
                    }
                }

                @Override
                public void onReset(Stream stream, ResetFrame frame, Callback callback) {
                    callback.succeeded();
                    terminal.complete(null);
                }

                @Override
                public void onFailure(Stream stream, int error, String reason, Throwable failure,
                                      Callback callback) {
                    callback.succeeded();
                    terminal.completeExceptionally(failure == null
                            ? new IOException("stream failure " + error + ": " + reason) : failure);
                }

                @Override
                public void onClosed(Stream stream) {
                    terminal.complete(null);
                }
            }).get(5, TimeUnit.SECONDS);
            accepted.get(5, TimeUnit.SECONDS);
        }

        void send(byte[] bytes) throws Exception {
            CompletableFuture<Void> sent = new CompletableFuture<>();
            stream.data(new DataFrame(stream.getId(), ByteBuffer.wrap(bytes), false),
                    Callback.from(() -> sent.complete(null), sent::completeExceptionally));
            sent.get(5, TimeUnit.SECONDS);
        }

        void reset() throws Exception {
            CompletableFuture<Void> reset = new CompletableFuture<>();
            stream.reset(new ResetFrame(stream.getId(), 0),
                    Callback.from(() -> reset.complete(null), reset::completeExceptionally));
            reset.get(5, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws Exception {
            if (stream != null && !stream.isClosed()) {
                stream.reset(new ResetFrame(stream.getId(), 0), Callback.NOOP);
            }
            client.stop();
            if (tls != null) {
                tls.stop();
            }
        }
    }

    record MaterialFixture(
            OrionKeyMaterial owner,
            X509Certificate serverCertificate,
            KeyPair trustedClientKey,
            X509Certificate trustedClientCertificate,
            KeyPair serverIssuerClientKey,
            X509Certificate serverIssuerClientCertificate) implements AutoCloseable {
        X509Certificate serverRootCertificate() throws java.security.GeneralSecurityException {
            return owner.certificateIdentity(new pro.deta.orion.keymaterial.TlsMaterialConfiguration(
                    owner.read(SHARED_MATERIAL.identityId()).id(), Optional.of(SERVER_ROOT), List.of(),
                    pro.deta.orion.keymaterial.TlsClientAuthentication.DISABLED)).issuerTrustAnchor().orElseThrow();
        }

        @Override
        public void close() {
            owner.close();
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant current) {
            this.current = new AtomicReference<>(current);
        }

        private void advance(Duration duration) {
            current.updateAndGet(value -> value.plus(duration));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    private static final class TestCertificateChain {
        private static final AtomicLong SERIAL = new AtomicLong(1);

        private static Authority root(String commonName) throws Exception {
            KeyPair keyPair = keyPair();
            X500Principal subject = new X500Principal("CN=" + commonName);
            return new Authority(keyPair, issue(subject, keyPair, subject, keyPair, true));
        }

        private static X509Certificate leaf(String commonName, KeyPair keyPair, Authority issuer)
                throws Exception {
            return issue(
                    issuer.certificate().getSubjectX500Principal(),
                    issuer.keyPair(),
                    new X500Principal("CN=" + commonName),
                    keyPair,
                    false);
        }

        private static KeyPair keyPair() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        }

        private static X509Certificate issue(
                X500Principal issuer,
                KeyPair issuerKeyPair,
                X500Principal subject,
                KeyPair subjectKeyPair,
                boolean authority) throws Exception {
            Instant now = Instant.now();
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    issuer,
                    BigInteger.valueOf(SERIAL.getAndIncrement()),
                    Date.from(now.minus(1, ChronoUnit.DAYS)),
                    Date.from(now.plus(30, ChronoUnit.DAYS)),
                    subject,
                    subjectKeyPair.getPublic());
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(authority));
            builder.addExtension(
                    Extension.keyUsage,
                    true,
                    new KeyUsage(authority
                            ? KeyUsage.keyCertSign | KeyUsage.cRLSign
                            : KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                    .build(issuerKeyPair.getPrivate());
            X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(signer));
            certificate.verify(issuerKeyPair.getPublic());
            return certificate;
        }

        private record Authority(KeyPair keyPair, X509Certificate certificate) {
        }
    }

    private record SharedMaterial(
            KeyMaterialId identityId,
            byte[] snapshot,
            X509Certificate serverCertificate,
            KeyPair trustedClientKey,
            X509Certificate trustedClientCertificate,
            KeyPair serverIssuerClientKey,
            X509Certificate serverIssuerClientCertificate) {
    }
}
