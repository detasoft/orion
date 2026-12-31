package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import pro.deta.orion.git.parser.v2.pkt.GitPktLine;
import pro.deta.orion.transport.client.Credentials;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitTcpClientTransportTest {
    @Test
    void sendsTheDecodedRepositoryPathExactlyOnce() throws Exception {
        String path = "/teams/café repo%20.git";
        String host = "127.0.0.1";
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName(host))) {
            listener.setSoTimeout(2000);
            int port = listener.getLocalPort();
            URI remote = new URI("git", null, host, port, path, null, null);
            GitTcpClientTransport transport = new GitTcpClientTransport(Credentials.none());
            try (GitClientTransportSession session = transport.open(InitialRequestService.UPLOAD_PACK,
                         URI.create(remote.toASCIIString()), GitClientOptions.defaults());
                 Socket accepted = listener.accept()) {
                accepted.setSoTimeout(2000);
                InputStream request = accepted.getInputStream();
                String header = new String(request.readNBytes(4), StandardCharsets.US_ASCII);
                byte[] payload = request.readNBytes(Integer.parseInt(header, 16) - 4);
                assertThat(payload).isEqualTo(
                        ("git-upload-pack " + path + "\0host=" + host + ":" + port + "\0")
                                .getBytes(StandardCharsets.UTF_8));
                byte[] flush = "0000".getBytes(StandardCharsets.US_ASCII);
                session.output().write(flush);
                session.finishRequest();
                assertThat(request.readNBytes(flush.length)).isEqualTo(flush);
                session.close();
                assertThat(request.read()).isEqualTo(-1);
            }
        }
    }

    @Test
    void checksServicePacketByteLimitBeforeConnecting() throws Exception {
        String host = "127.0.0.1";
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName(host))) {
            listener.setSoTimeout(2000);
            String authority = host + ":" + listener.getLocalPort();
            String prefix = "git-upload-pack /é\0host=" + authority + "\0";
            int remaining = GitPktLine.MAX_PKT_LINE_LENGTH - 4 - prefix.getBytes(StandardCharsets.UTF_8).length;
            String url = "git://" + authority + "/é" + "a".repeat(remaining);
            GitTcpClientTransport transport = new GitTcpClientTransport(Credentials.none());
            try (GitClientTransportSession session = transport.open(
                    InitialRequestService.UPLOAD_PACK, URI.create(url), GitClientOptions.defaults());
                 Socket accepted = listener.accept()) {
                accepted.setSoTimeout(2000);
                byte[] packet = accepted.getInputStream().readNBytes(GitPktLine.MAX_PKT_LINE_LENGTH);
                assertThat(packet).hasSize(GitPktLine.MAX_PKT_LINE_LENGTH);
                assertThat(new String(packet, 0, 4, StandardCharsets.US_ASCII)).isEqualTo("fff0");
            }
            assertThatThrownBy(() -> transport.open(
                    InitialRequestService.UPLOAD_PACK, URI.create(url + "a"), GitClientOptions.defaults()))
                    .isInstanceOfSatisfying(GitClientTransportException.class, error -> {
                        assertThat(error.kind()).isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
                        assertThat(error.retryable()).isFalse();
                    });
            listener.setSoTimeout(100);
            assertThatThrownBy(listener::accept).isInstanceOf(SocketTimeoutException.class);
        }
    }

    @Test
    void rejectsPathContainingTheFieldDelimiterBeforeConnecting() throws Exception {
        URI remote = new URI("git", null, "127.0.0.1", 9418, "/repo\0name", null, null);
        assertThatThrownBy(() -> new GitTcpClientTransport(Credentials.none())
                .open(InitialRequestService.UPLOAD_PACK, remote, GitClientOptions.defaults()))
                .isInstanceOf(GitClientTransportException.class)
                .extracting(error -> ((GitClientTransportException) error).kind())
                .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void rejectsNonGitUrisBeforeOpeningConnection() {
        GitTcpClientTransport transport = new GitTcpClientTransport(Credentials.none());

        assertThatThrownBy(() -> transport.open(
                InitialRequestService.UPLOAD_PACK,
                URI.create("https://example.invalid/repository.git"),
                GitClientOptions.defaults()))
                .isInstanceOf(GitClientTransportException.class)
                .extracting(error -> ((GitClientTransportException) error).kind())
                .isEqualTo(GitClientFailure.Kind.PROTOCOL_UNSUPPORTED);
    }

    @Test
    void rejectsCredentialsInGitUri() {
        GitTcpClientTransport transport = new GitTcpClientTransport(Credentials.none());

        assertThatThrownBy(() -> transport.open(
                InitialRequestService.UPLOAD_PACK,
                URI.create("git://secret@example.invalid/repository.git"),
                GitClientOptions.defaults()))
                .isInstanceOf(GitClientTransportException.class)
                .hasMessageNotContaining("secret");
    }
}
