package pro.deta.orion.git.proxy;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.transport.client.SshCredentials;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.Test;
import pro.deta.orion.git.client.GitClientFailure;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.client.GitClientResult;
import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import pro.deta.orion.git.client.HostKeyRejectedException;

import java.io.IOException;
import java.net.URI;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static pro.deta.orion.git.proxy.GitProxyConfiguration.SyncStatus.AUTHENTICATION_FAILED;
import static pro.deta.orion.git.proxy.GitProxyConfiguration.SyncStatus.UNAVAILABLE;

class BootstrapGitProxyExceptionTest {
    @Test
    void retainsTheOriginalCauseAndItsSuppressedErrorsWithoutChangingTheOuterMessage() {
        IOException root = new IOException("upstream detail");
        IOException suppressed = new IOException("close failure");
        root.addSuppressed(suppressed);
        BootstrapGitProxyException exception = new BootstrapGitProxyException("upstream discovery",
                new GitClientFailure(GitClientFailure.Kind.AUTHENTICATION_FAILED, GitClientFailure.Phase.OPEN,
                        false, "client detail", root));

        assertThat(exception).hasMessage("Remote Git bootstrap failed during upstream discovery");
        assertThat(exception.status()).isEqualTo(AUTHENTICATION_FAILED);
        assertThat(exception.getCause()).isSameAs(root);
        assertThat(exception.getCause().getSuppressed()).containsExactly(suppressed);
    }

    @Test
    void preservesTheRejectedSshHostKeyInTheCauseChain() throws Exception {
        try (SshServer server = SshServer.setUpDefaultServer();
             Credentials credentials = SshCredentials.password("password".toCharArray(), Set.of())) {
            server.setHost("127.0.0.1");
            server.setPort(0);
            server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
            server.start();
            URI remote = URI.create("ssh://git@127.0.0.1:" + server.getPort() + "/repo");
            GitClientResult<?> discovery = GitClientRepository.open(remote, credentials)
                    .discover(InitialRequestService.UPLOAD_PACK);
            assertThat(discovery).isInstanceOf(GitClientResult.Failed.class);
            GitClientFailure rejected = ((GitClientResult.Failed<?>) discovery).failure();
            assertThat(rejected.kind()).isEqualTo(GitClientFailure.Kind.VERIFICATION_FAILED);
            assertThat(rejected.phase()).isEqualTo(GitClientFailure.Phase.OPEN);
            BootstrapGitProxyException exception = new BootstrapGitProxyException("upstream discovery", rejected);

            assertThat(exception.status()).isEqualTo(UNAVAILABLE);
            assertThat(exception.getCause()).isSameAs(rejected.cause());
            assertThat(exception.getCause().getCause())
                    .isInstanceOfSatisfying(HostKeyRejectedException.class, key -> {
                        assertThat(key.host()).isEqualTo("127.0.0.1");
                        assertThat(key.port()).isEqualTo(server.getPort());
                        assertThat(key.serverKey()).isNotNull();
                    });
        }
    }

    @Test
    void allowsFailuresWithoutACause() {
        BootstrapGitProxyException exception = new BootstrapGitProxyException("upstream discovery",
                new GitClientFailure(GitClientFailure.Kind.SERVER_ERROR, GitClientFailure.Phase.ADVERTISEMENT,
                        false, "server error", null));
        assertThat(exception.status()).isEqualTo(UNAVAILABLE);
        assertThat(exception.getCause()).isNull();
    }
}
