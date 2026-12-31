package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Each GitRepository exchange chooses its commands from the advertisement of its own session. */
class GitClientRepositoryExchangeTest {
    private static final String OLD = "1".repeat(40);
    private static final String NEW = "2".repeat(40);
    private static final URI REMOTE = URI.create("ssh://example.test/repository.git");

    @Test
    void preservesLocalPackSourceFailure() {
        OneSessionTransport transport = new OneSessionTransport(advertisement("report-status"));
        GitClientRepository repository = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());
        RefUpdate update = RefUpdate.fromWire("refs/heads/main", OLD, NEW);
        IOException failure = new IOException("Cannot read local pack");

        assertThatThrownBy(() -> repository.push(List.of(update), false, out -> {
            throw failure;
        })).isSameAs(failure);
    }

    @Test
    void preservesTransportFailureDuringPackWrite() {
        OneSessionTransport transport = new OneSessionTransport(advertisement("report-status"));
        GitClientRepository repository = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());
        RefUpdate update = RefUpdate.fromWire("refs/heads/main", OLD, NEW);

        assertThatThrownBy(() -> repository.push(List.of(update), false, out -> {
            transport.writeFailure = new IOException("Connection lost");
            out.flush();
        })).isInstanceOfSatisfying(GitClientException.class, error -> {
            assertThat(error.failure().kind()).isEqualTo(GitClientFailure.Kind.TRANSPORT_UNAVAILABLE);
            assertThat(error.failure().retryable()).isTrue();
            assertThat(error.getCause()).isSameAs(transport.writeFailure);
        });
    }

    @Test
    void pushSendsAdvertisedOldIdChosenInTheSameSession() throws Exception {
        OneSessionTransport transport = new OneSessionTransport(
                advertisement("report-status"), packet("unpack ok\n"), packet("ok refs/heads/main\n"), flush());

        GitRepository.PushResult result = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                .push(advertised -> List.of(RefUpdate.fromWire(
                        "refs/heads/main", advertised.get("refs/heads/main"), NEW)), false, out -> { });

        assertThat(transport.opens).isOne();
        assertThat(transport.output.toString(StandardCharsets.US_ASCII))
                .contains(OLD + " " + NEW + " refs/heads/main");
        assertThat(result.refs()).extracting(RefUpdateResult::status)
                .containsExactly(RefUpdateResult.Status.APPLIED);
    }

    @Test
    void fetchWithoutWantsSendsNoWantAndReadsNoPack() throws Exception {
        OneSessionTransport transport = new OneSessionTransport(advertisement("side-band"));

        new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()).fetch(new GitRepository.Fetch() {
            @Override
            public List<ObjectId> wants(Map<String, String> refs) {
                return List.of();
            }

            @Override
            public List<ObjectId> haves() {
                return List.of(new ObjectId(OLD));
            }

            @Override
            public void ingest(BufferedByteInputV2 input) {
                throw new AssertionError("Unexpected pack");
            }
        });

        assertThat(transport.opens).isOne();
        assertThat(transport.output.toString(StandardCharsets.US_ASCII)).doesNotContain("want", "have");
    }

    @Test
    void remoteUnpackFailureIsStorageErrorForEveryCommand() throws Exception {
        OneSessionTransport transport = new OneSessionTransport(advertisement("report-status"),
                packet("unpack index-pack abnormal exit\n"), packet("ng refs/heads/main unpacker error\n"),
                packet("ng refs/heads/topic unpacker error\n"), flush());
        RefUpdate main = RefUpdate.fromWire("refs/heads/main", OLD, NEW);
        RefUpdate topic = RefUpdate.fromWire("refs/heads/topic", "0".repeat(40), NEW);

        GitRepository.PushResult result = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                .push(List.of(main, topic), false, out -> { });

        assertThat(result.refs()).extracting(RefUpdateResult::status).containsExactly(
                RefUpdateResult.Status.STORAGE_ERROR, RefUpdateResult.Status.STORAGE_ERROR);
    }

    private static byte[] advertisement(String capabilities) {
        return concat(packet(OLD + " refs/heads/main\0" + capabilities + "\n"), flush());
    }

    private static byte[] packet(String payload) {
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        return concat("%04x".formatted(bytes.length + 4).getBytes(StandardCharsets.US_ASCII), bytes);
    }

    private static byte[] flush() {
        return "0000".getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] concat(byte[]... chunks) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) result.writeBytes(chunk);
        return result.toByteArray();
    }

    /** Serves one scripted session and counts how many sessions the client opens. */
    private static final class OneSessionTransport implements GitClientTransport {
        private final byte[] response;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private int opens;
        private IOException writeFailure;

        private OneSessionTransport(byte[]... response) {
            this.response = concat(response);
        }

        @Override
        public GitClientTransportSession open(InitialRequestService service, URI remoteUri, GitClientOptions options) {
            opens++;
            BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(response));
            BufferedByteOutput sink = new BufferedByteOutput() {
                @Override
                public void write(ByteBuf buffer) {
                    byte[] chunk = new byte[buffer.readableBytes()];
                    buffer.getBytes(buffer.readerIndex(), chunk);
                    output.writeBytes(chunk);
                }

                @Override
                public void flush() throws IOException {
                    if (writeFailure != null) throw writeFailure;
                }
            };
            return new GitClientTransportSession() {
                @Override
                public BufferedByteInputV2 input() {
                    return input;
                }

                @Override
                public BufferedByteOutput output() {
                    return sink;
                }

                @Override
                public void close() {
                }
            };
        }
    }
}
