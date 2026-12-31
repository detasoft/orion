package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import io.netty.buffer.ByteBuf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static pro.deta.orion.git.client.GitClientExchanges.fetch;
import static pro.deta.orion.git.client.GitClientExchanges.push;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitBlockingClientsTest {
    private static final String OLD_ID =
            "1111111111111111111111111111111111111111";
    private static final String NEW_ID =
            "2222222222222222222222222222222222222222";
    private static final URI REMOTE = URI.create("ssh://example.test/repository.git");

    @Test
    void peerFetchSelectsAndReadsPackInOneSession() throws IOException {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("side-band"), packet("NAK\n"), sideBandPacket(1, new byte[]{1, 2}), flush()));
        GitRepository peer = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());
        ByteArrayOutputStream received = new ByteArrayOutputStream();
        peer.fetch(new GitRepository.Fetch() {
            @Override
            public List<ObjectId> wants(Map<String, String> refs) {
                return List.of(new ObjectId(refs.get("refs/heads/main")));
            }

            @Override
            public List<ObjectId> haves() {
                return List.of(new ObjectId(NEW_ID));
            }

            @Override
            public void ingest(BufferedByteInputV2 input) throws IOException {
                received.write(input.readBytes(2));
            }
        });
        assertThat(transport.opens).isOne();
        assertThat(transport.session.output.ascii()).contains("want " + OLD_ID, "have " + NEW_ID);
        assertThat(received.toByteArray()).containsExactly(1, 2);
    }

    @Test
    void peerPreservesLocalSelectionFailure() {
        RecordingTransport transport = new RecordingTransport(advertisement("report-status"));
        GitRepository peer = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());
        IOException local = new IOException("Cannot read local refs");
        assertThatThrownBy(() -> peer.push(refs -> { throw local; }, false, out -> { })).isSameAs(local);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void peerPushCanDeclineAfterDiscoveryWithoutWritingCommands() throws IOException {
        RecordingTransport transport = new RecordingTransport(advertisement("report-status"));
        GitRepository peer = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());
        GitRepository.PushResult result = peer.push(refs -> {
            assertThat(refs).containsEntry("refs/heads/main", OLD_ID);
            return List.of();
        }, false, out -> { throw new AssertionError("Unexpected pack"); });
        assertThat(result.refs()).isEmpty();
        assertThat(transport.opens).isOne();
        assertThat(transport.session.output.bytes()).isEmpty();
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void peerPushReportsStatusesInCommandOrderRegardlessOfServerOrder() throws IOException {
        RecordingTransport transport = new RecordingTransport(concat(advertisement("report-status"),
                packet("unpack ok\n"), packet("ng refs/heads/topic ACCESS_DENIED\n"),
                packet("ok refs/heads/main\n"), flush()));
        GitRepository peer = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());
        RefUpdate main = RefUpdate.fromWire("refs/heads/main", OLD_ID, NEW_ID);
        RefUpdate topic = RefUpdate.fromWire("refs/heads/topic", "0".repeat(40), NEW_ID);
        GitRepository.PushResult result = peer.push(List.of(main, topic), false, out -> out.write(new byte[]{1}));
        assertThat(transport.opens).isOne();
        assertThat(result.refs()).extracting(RefUpdateResult::update).containsExactly(main, topic);
        assertThat(result.refs()).extracting(RefUpdateResult::status)
                .containsExactly(RefUpdateResult.Status.APPLIED, RefUpdateResult.Status.REJECTED);
    }

    @Test
    void returnsReaderValueAfterConsumingTrailingProgressAndClosesBorrowedInput() {
        List<String> progress = new ArrayList<>();
        BufferedByteInputV2[] borrowed = new BufferedByteInputV2[1];
        RecordingTransport transport = new RecordingTransport(concat(advertisement("side-band"),
                packet("NAK\n"), sideBandPacket(1, new byte[]{1, 2, 3}),
                sideBandPacket(2, "finished\n".getBytes(StandardCharsets.UTF_8)), flush()));
        GitUploadPackRequest<String> request = new GitUploadPackRequest<>(List.of(OLD_ID), List.of(), input -> {
            borrowed[0] = input;
            assertThat(transport.session.closed).isFalse();
            assertThat(progress).isEmpty();
            assertThat(input.readBytes(3)).containsExactly(1, 2, 3);
            assertThat(progress).isEmpty();
            return "parsed";
        }, progress::add);

        GitUploadPackResult<String> result = success(fetch(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()), request));

        assertThat(result.pack()).isEqualTo("parsed");
        assertThat(result.packBytes()).isEqualTo(3);
        assertThat(progress).containsExactly("finished\n");
        assertThat(transport.session.closed).isTrue();
        assertThatThrownBy(() -> borrowed[0].buffer()).isInstanceOf(IOException.class);
    }

    @ParameterizedTest
    @CsvSource({"fatal,SIDE_BAND_ERROR", "missing,UNEXPECTED_END_OF_STREAM", "trailing,MALFORMED_RESPONSE"})
    void rejectsResponseErrorsAfterTheReaderReturns(String ending, GitClientFailure.Kind kind) {
        byte[] tail = switch (ending) {
            case "fatal" -> sideBandPacket(3, "failed\n".getBytes(StandardCharsets.UTF_8));
            case "missing" -> new byte[0];
            default -> concat(sideBandPacket(1, new byte[]{4}), flush());
        };
        RecordingTransport transport = new RecordingTransport(concat(advertisement("side-band"),
                packet("NAK\n"), sideBandPacket(1, new byte[]{1, 2, 3}), tail));
        GitClientResult<GitUploadPackResult<byte[]>> result = fetch(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()),
                GitUploadPackRequest.of(OLD_ID, input -> input.readBytes(3)));

        assertThat(failure(result).kind()).isEqualTo(kind);
        assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.PACK_TRANSFER);
        assertThat(transport.session.closed).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enforcesFetchPackLimitWhileTheReaderPulls(boolean sideBand) {
        byte[] data = new byte[]{1, 2, 3, 4};
        RecordingTransport transport = new RecordingTransport(concat(advertisement(sideBand ? "side-band" : ""),
                packet("NAK\n"), sideBand ? concat(sideBandPacket(1, data), flush()) : data));
        GitClientOptions defaults = GitClientOptions.defaults();
        GitClientOptions options = new GitClientOptions(defaults.connectTimeout(), defaults.readTimeout(),
                defaults.writeTimeout(), defaults.operationTimeout(), 3);
        GitClientResult<GitUploadPackResult<byte[]>> result = fetch(new GitClientRepository(
                REMOTE, transport, options),
                GitUploadPackRequest.of(OLD_ID, input -> input.newInputStream().readAllBytes()));

        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.PACK_SIZE_LIMIT_EXCEEDED);
        assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.PACK_TRANSFER);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void closesTransportWhenThePackReaderFails() {
        IOException error = new IOException("reader failure");
        RecordingTransport transport = new RecordingTransport(concat(advertisement(""), packet("NAK\n")));
        GitRepository repository = new GitClientRepository(REMOTE, transport, GitClientOptions.defaults());

        assertThatThrownBy(() -> repository.fetch(new GitRepository.Fetch() {
            @Override
            public List<ObjectId> wants(Map<String, String> refs) {
                return List.of(new ObjectId(OLD_ID));
            }

            @Override
            public List<ObjectId> haves() {
                return List.of();
            }

            @Override
            public void ingest(BufferedByteInputV2 input) throws IOException {
                throw error;
            }
        })).isSameAs(error);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void fetchesLargeSideBandPackOnVirtualThreadFromFragmentedInput()
            throws Exception {
        byte[] firstPackPart = new byte[65_000];
        for (int index = 0; index < firstPackPart.length; index++) {
            firstPackPart[index] = (byte) index;
        }
        byte[] secondPackPart = repeated((byte) 'b', 5_000);
        byte[] response = concat(
                advertisement("side-band-64k multi_ack_detailed"),
                packet("NAK\n"),
                sideBandPacket(1, firstPackPart),
                sideBandPacket(2, "объекты: 70 000 🚀\n".getBytes(
                        StandardCharsets.UTF_8)),
                sideBandPacket(1, secondPackPart),
                flush());
        RecordingTransport transport = new RecordingTransport(response);
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        List<String> progress = new ArrayList<>();
        GitUploadPackRequest<Long> request = new GitUploadPackRequest<>(
                List.of(OLD_ID),
                List.of(NEW_ID),
                input -> input.newInputStream().transferTo(pack),
                progress::add);

        GitClientResult<GitUploadPackResult<Long>> result =
                fetch(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        GitUploadPackResult<Long> value = success(result);
        assertThat(value.packBytes()).isEqualTo(70_000);
        assertThat(pack.toByteArray()).isEqualTo(concat(
                firstPackPart, secondPackPart));
        assertThat(progress).containsExactly("объекты: 70 000 🚀\n");
        assertThat(value.advertisement().refs())
                .extracting(GitRemoteAdvertisement.Ref::name)
                .containsExactly("refs/heads/main");
        assertThat(transport.service).isEqualTo(InitialRequestService.UPLOAD_PACK);
        assertThat(transport.openedOnVirtualThread).isTrue();
        assertThat(transport.session.closed).isTrue();
        assertThat(transport.session.output.ascii())
                .contains("want " + OLD_ID
                        + " side-band-64k multi_ack_detailed\n")
                .contains("have " + NEW_ID + "\n")
                .contains("done\n");
    }

    @Test
    void fetchesRawPackWhenRemoteDoesNotAdvertiseSideBand() {
        byte[] packBytes = "PACKraw-payload".getBytes(StandardCharsets.US_ASCII);
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement(""),
                packet("NAK\n"),
                packBytes));
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        GitUploadPackRequest<Long> request = new GitUploadPackRequest<>(
                List.of(OLD_ID),
                List.of(),
                input -> input.newInputStream().transferTo(pack),
                ignored -> { });

        GitClientResult<GitUploadPackResult<Long>> result =
                fetch(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        assertThat(success(result).packBytes()).isEqualTo(packBytes.length);
        assertThat(pack.toByteArray()).isEqualTo(packBytes);
        assertThat(transport.session.output.ascii())
                .contains("want " + OLD_ID + "\n")
                .doesNotContain("side-band");
    }

    @Test
    void consumesDetailedAcknowledgmentsBeforeCopyingTheRawPack() {
        byte[] packBytes = "PACKraw-payload".getBytes(StandardCharsets.US_ASCII);
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("multi_ack_detailed"),
                packet("ACK " + OLD_ID + " common\n"),
                packet("ACK " + NEW_ID + " common\n"),
                packet("ACK " + NEW_ID + " ready\n"),
                packet("ACK " + NEW_ID + "\n"), packBytes));
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        GitUploadPackRequest<Long> request = new GitUploadPackRequest<>(List.of(OLD_ID), List.of(NEW_ID),
                input -> input.newInputStream().transferTo(pack), ignored -> { });
        GitClientResult<GitUploadPackResult<Long>> result = fetch(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()), request);
        assertThat(success(result).packBytes()).isEqualTo(packBytes.length);
        assertThat(pack.toByteArray()).isEqualTo(packBytes);
        assertThat(transport.session.output.ascii()).contains(" multi_ack_detailed\n").doesNotContain("side-band");
    }

    @Test
    void rejectsNonAsciiAndControlBytesInAcknowledgmentsBeforeReadingPack() {
        for (String suffix : List.of("я", "\t")) {
            RecordingTransport transport = new RecordingTransport(concat(
                    advertisement("multi_ack_detailed"),
                    packet("ACK " + OLD_ID + suffix + " common\n"), packet("NAK\n"),
                    "PACKpayload".getBytes(StandardCharsets.US_ASCII)));
            ByteArrayOutputStream pack = new ByteArrayOutputStream();
            GitUploadPackRequest<Long> request = GitUploadPackRequest.of(
                    OLD_ID, input -> input.newInputStream().transferTo(pack));

            GitClientResult<GitUploadPackResult<Long>> result = fetch(new GitClientRepository(
                    REMOTE, transport, GitClientOptions.defaults()), request);

            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
            assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.NEGOTIATION);
            assertThat(pack.size()).isZero();
            assertThat(transport.session.closed).isTrue();
        }
    }

    @Test
    void failsWhenDetailedAcknowledgmentsEndWithoutATerminalResponse() {
        RecordingTransport transport = new RecordingTransport(concat(advertisement("multi_ack_detailed"),
                packet("ACK " + NEW_ID + " common\n")));
        ByteArrayOutputStream pack = new ByteArrayOutputStream();
        GitUploadPackRequest<Long> request = new GitUploadPackRequest<>(List.of(OLD_ID), List.of(NEW_ID),
                input -> input.newInputStream().transferTo(pack), ignored -> { });
        GitClientResult<GitUploadPackResult<Long>> result = fetch(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()), request);
        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.UNEXPECTED_END_OF_STREAM);
        assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.NEGOTIATION);
        assertThat(pack.size()).isZero();
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void acceptsShallowBoundaryInAdvertisement() {
        RecordingTransport transport = new RecordingTransport(concat(
                packet("shallow " + NEW_ID + "\n"),
                advertisement("side-band")));

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(success(result).capabilities()).containsExactly("side-band");
        assertThat(success(result).refs())
                .extracting(GitRemoteAdvertisement.Ref::name)
                .containsExactly("refs/heads/main");
    }

    @Test
    void reportsEarlyEndOfUploadPackAndClosesTransport() {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("side-band-64k"),
                packet("NAK\n")));
        GitUploadPackRequest<Long> request = GitUploadPackRequest.of(
                OLD_ID,
                input -> input.newInputStream().transferTo(java.io.OutputStream.nullOutputStream()));

        GitClientResult<GitUploadPackResult<Long>> result =
                fetch(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        assertThat(failure(result).kind()).isEqualTo(
                GitClientFailure.Kind.UNEXPECTED_END_OF_STREAM);
        assertThat(failure(result).phase()).isEqualTo(
                GitClientFailure.Phase.NEGOTIATION);
        assertThat(transport.session.closed).isTrue();
    }

    @ParameterizedTest
    @CsvSource({
            "zzzz, MALFORMED_RESPONSE",
            "0003, MALFORMED_RESPONSE",
            "fff1, MALFORMED_RESPONSE",
            "'', UNEXPECTED_END_OF_STREAM",
            "00, UNEXPECTED_END_OF_STREAM",
            "0008ab, UNEXPECTED_END_OF_STREAM"
    })
    void distinguishesMalformedAdvertisementHeadersFromEofAndClosesTransport(
            String response, GitClientFailure.Kind expected) {
        RecordingTransport transport = new RecordingTransport(response.getBytes(StandardCharsets.US_ASCII));

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(failure(result).kind()).isEqualTo(expected);
        assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.ADVERTISEMENT);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void preservesAuthenticationFailureFromTransport() {
        GitClientTransport transport = (service, remoteUri, options) -> {
            throw new GitClientTransportException(
                    GitClientFailure.Kind.AUTHENTICATION_FAILED,
                    false,
                    "Remote authentication failed");
        };

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(failure(result).kind()).isEqualTo(
                GitClientFailure.Kind.AUTHENTICATION_FAILED);
        assertThat(failure(result).retryable()).isFalse();
    }

    @Test
    void discoversEmptyRepositoryAdvertisement() {
        byte[] emptyAdvertisement = concat(
                packet(GitClientValidation.NULL_ID
                        + " capabilities^{}\0side-band-64k\n"),
                flush());
        RecordingTransport transport = new RecordingTransport(
                emptyAdvertisement);

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(success(result).refs()).isEmpty();
        assertThat(success(result).capabilities()).containsExactly("side-band-64k");
        assertThat(transport.session.closed).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void discoversEmptyAdvertisementTerminatedByFlush(boolean versionOne) {
        byte[] version = versionOne ? packet("version 1\n") : new byte[0];
        RecordingTransport transport = new RecordingTransport(concat(version, flush()));

        GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults())
                .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(success(result).refs()).isEmpty();
        assertThat(success(result).capabilities()).isEmpty();
        assertThat(transport.session.closed).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"''", "00"})
    void rejectsVersionOneAdvertisementWithoutFlush(String incompleteFlush) {
        RecordingTransport transport = new RecordingTransport(concat(
                packet("version 1\n"), incompleteFlush.getBytes(StandardCharsets.US_ASCII)));

        GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults())
                .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.UNEXPECTED_END_OF_STREAM);
        assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.ADVERTISEMENT);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void pushesPackAndReturnsRemoteRefRejection() throws Exception {
        byte[] report = concat(
                packet("unpack ok\n"),
                packet("ng refs/heads/main non-fast-forward\n"),
                flush());
        byte[] response = concat(
                advertisement("report-status side-band-64k"),
                sideBandPacket(1, report),
                flush());
        RecordingTransport transport = new RecordingTransport(response);
        byte[] pack = "PACKpayload".getBytes(StandardCharsets.US_ASCII);
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(
                        OLD_ID, NEW_ID, "refs/heads/main")),
                output -> output.write(pack));

        GitClientResult<GitReceivePackResult> result =
                push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        GitReceivePackResult value = success(result);
        assertThat(value.accepted()).isFalse();
        assertThat(value.unpackStatus()).isEqualTo("ok");
        assertThat(value.refs()).containsExactly(
                new GitReceivePackResult.RefStatus(
                        "refs/heads/main", false, "non-fast-forward"));
        assertThat(transport.service).isEqualTo(InitialRequestService.RECEIVE_PACK);
        assertThat(transport.session.output.bytes()).endsWith(pack);
        assertThat(transport.session.output.ascii())
                .contains("\0report-status side-band-64k\n");
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void omitsThePackForAtomicDeletionOfMultipleRefs() {
        String branch = "refs/heads/main";
        String tag = "refs/tags/obsolete";
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("report-status atomic delete-refs"),
                packet("unpack ok\n"), packet("ok " + branch + "\n"), packet("ok " + tag + "\n"), flush()));
        GitReceivePackRequest request = new GitReceivePackRequest(List.of(
                new GitReceivePackRequest.Command(OLD_ID, GitClientValidation.NULL_ID, branch),
                new GitReceivePackRequest.Command(OLD_ID, GitClientValidation.NULL_ID, tag)),
                output -> output.write("PACK".getBytes(StandardCharsets.US_ASCII)), true);

        GitReceivePackResult result = success(push(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()), request));

        assertThat(result.accepted()).isTrue();
        assertThat(transport.session.output.ascii()).endsWith("0000");
    }

    @Test
    void acceptsReceivePackObjectHintsWithoutAdvertisingThemAsRefs() {
        String ref = "refs/heads/main";
        byte[] response = concat(
                packet(NEW_ID + " .have\0report-status\n"),
                packet(OLD_ID + " .have\n"),
                packet(OLD_ID + " " + ref + "\n"),
                flush());
        RecordingTransport discovery = new RecordingTransport(response);
        GitRemoteAdvertisement advertisement = success(new GitClientRepository(
                REMOTE, discovery, GitClientOptions.defaults())
                .discover(InitialRequestService.RECEIVE_PACK));
        assertThat(advertisement.capabilities()).containsExactly("report-status");
        assertThat(advertisement.refs()).extracting(GitRemoteAdvertisement.Ref::name).containsExactly(ref);
        assertThat(advertisement.findRef(ref).orElseThrow().objectId()).isEqualTo(OLD_ID);

        RecordingTransport push = new RecordingTransport(concat(response,
                packet("unpack ok\n"), packet("ok " + ref + "\n"), flush()));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, ref)), output -> {});
        assertThat(success(push(new GitClientRepository(REMOTE, push, GitClientOptions.defaults()), request))
                .accepted()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"RECEIVE_PACK, z", "UPLOAD_PACK, a"})
    void rejectsUnexpectedObjectHints(InitialRequestService service, String objectIdDigit) {
        RecordingTransport transport = new RecordingTransport(
                concat(packet(objectIdDigit.repeat(40) + " .have\n"), flush()));
        GitClientOptions options = GitClientOptions.defaults();
        GitClientResult<GitRemoteAdvertisement> result = switch (service) {
            case RECEIVE_PACK -> new GitClientRepository(REMOTE, transport, options)
                    .discover(InitialRequestService.RECEIVE_PACK);
            case UPLOAD_PACK -> new GitClientRepository(REMOTE, transport, options)
                    .discover(InitialRequestService.UPLOAD_PACK);
        };
        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
    }

    @Test
    void discoversAsciiAndUnicodeRefsWithPeeledTags() {
        RecordingTransport transport = new RecordingTransport(concat(
                packet(OLD_ID + " refs/heads/main\0report-status\n"),
                packet(NEW_ID + " refs/heads/ветка-🚀\n"),
                packet(OLD_ID + " refs/tags/версия\n"),
                packet(NEW_ID + " refs/tags/версия^{}\n"), flush()));
        GitRemoteAdvertisement advertisement = success(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults())
                .discover(InitialRequestService.UPLOAD_PACK));
        assertThat(advertisement.findRef("refs/heads/main").orElseThrow().objectId()).isEqualTo(OLD_ID);
        assertThat(advertisement.findRef("refs/heads/ветка-🚀").orElseThrow().objectId()).isEqualTo(NEW_ID);
        assertThat(advertisement.findRef("refs/tags/версия").orElseThrow().peeledObjectId()).contains(NEW_ID);
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void pushesUnicodeRefAndReadsItsStatus(boolean sideBand) {
        String ref = "refs/heads/ветка-🚀";
        byte[] report = concat(packet("unpack ok\n"), packet("ok " + ref + "\n"), flush());
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("report-status" + (sideBand ? " side-band-64k" : "")),
                sideBand ? concat(sideBandPacket(1, report), flush()) : report));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, ref)), output -> { }, false);
        GitReceivePackResult result = success(push(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()), request));
        assertThat(result.accepted()).isTrue();
        assertThat(result.refs()).containsExactly(new GitReceivePackResult.RefStatus(ref, true, ""));
        assertThat(new String(transport.session.output.bytes(), StandardCharsets.UTF_8))
                .contains(OLD_ID + " " + NEW_ID + " " + ref + "\0report-status");
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void rejectsInvalidUtf8AndControlBytesInPushStatus(boolean sideBand) {
        for (byte[] invalid : List.of(
                new byte[] {(byte) 0xc3, 0x28}, new byte[] {0x01}, new byte[] {0x09}, new byte[] {0x7f})) {
            byte[] report = concat(packet("unpack ok\n"), packet(concat(
                    "ng refs/heads/main rejected ".getBytes(StandardCharsets.UTF_8), invalid)), flush());
            RecordingTransport transport = new RecordingTransport(pushStatusResponse(sideBand, report));
            GitReceivePackRequest request = new GitReceivePackRequest(
                    List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                    output -> { });

            GitClientResult<GitReceivePackResult> result = push(new GitClientRepository(
                    REMOTE, transport, GitClientOptions.defaults()), request);

            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
            assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.REPORT_STATUS);
            assertThat(transport.session.closed).isTrue();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, 0", "true, 0", "false, 1", "true, 1"})
    void enforcesPushStatusSizeLimit(boolean sideBand, int excessBytes) {
        int reportBytes = 1024 * 1024 + excessBytes;
        List<GitReceivePackRequest.Command> commands = new ArrayList<>();
        List<GitReceivePackResult.RefStatus> expected = new ArrayList<>();
        ByteArrayOutputStream report = new ByteArrayOutputStream();
        report.writeBytes(packet("unpack ok\n"));
        for (int index = 0; index < 17; index++) {
            String ref = "refs/heads/branch-" + index;
            commands.add(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, ref));
            String prefix = "ng " + ref + " ";
            int packetBytes = (reportBytes - report.size() - flush().length) / (17 - index);
            int reasonBytes = packetBytes - 4 - prefix.getBytes(StandardCharsets.UTF_8).length - 1;
            String reason = "я".repeat(reasonBytes / 2) + "x".repeat(reasonBytes % 2);
            expected.add(new GitReceivePackResult.RefStatus(ref, false, reason));
            report.writeBytes(packet(prefix + reason + "\n"));
        }
        report.writeBytes(flush());
        RecordingTransport transport = new RecordingTransport(pushStatusResponse(sideBand, report.toByteArray()));
        GitReceivePackRequest request = new GitReceivePackRequest(commands, output -> { });

        GitClientResult<GitReceivePackResult> result = push(new GitClientRepository(
                REMOTE, transport, GitClientOptions.defaults()), request);

        if (excessBytes == 0) {
            GitReceivePackResult status = success(result);
            assertThat(status.accepted()).isFalse();
            assertThat(status.unpackStatus()).isEqualTo("ok");
            assertThat(status.refs()).containsExactlyElementsOf(expected);
        } else {
            assertThat(result instanceof GitClientResult.Failed<?>).as("oversized report rejected").isTrue();
            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
            assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.REPORT_STATUS);
        }
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void rejectsInvalidUtf8AndControlBytesInAdvertisedNames() {
        for (byte[] suffix : List.of(new byte[] {(byte) 0xc3, 0x28}, new byte[] {0x7f}, new byte[] {0x01})) {
            RecordingTransport transport = new RecordingTransport(concat(
                    packet(concat((OLD_ID + " refs/heads/").getBytes(StandardCharsets.UTF_8), suffix)), flush()));
            GitClientResult<GitRemoteAdvertisement> result = new GitClientRepository(
                    REMOTE, transport, GitClientOptions.defaults())
                    .discover(InitialRequestService.UPLOAD_PACK);
            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
        }
    }

    @Test
    void rejectsForbiddenCharactersAndUnpairedSurrogatesInUnicodeRefs() {
        for (String suffix : List.of(" bad", "\n", "\u007f", "..bad", "~", "\ud800", "\udc00")) {
            assertThatThrownBy(() -> new GitReceivePackRequest.Command(
                    OLD_ID, NEW_ID, "refs/heads/ветка" + suffix)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void peerRequestsAtomicOnlyForMultipleCommands() throws IOException {
        RefUpdate main = RefUpdate.fromWire("refs/heads/main", OLD_ID, NEW_ID);
        RefUpdate topic = RefUpdate.fromWire("refs/heads/topic", "0".repeat(40), NEW_ID);
        RecordingTransport single = new RecordingTransport(concat(advertisement("report-status atomic"),
                packet("unpack ok\n"), packet("ok refs/heads/main\n"), flush()));
        new GitClientRepository(REMOTE, single, GitClientOptions.defaults())
                .push(List.of(main), true, out -> { });
        assertThat(single.session.output.ascii()).contains("\0report-status\n");

        RecordingTransport batch = new RecordingTransport(concat(advertisement("report-status atomic"),
                packet("unpack ok\n"), packet("ok refs/heads/main\n"), packet("ok refs/heads/topic\n"), flush()));
        new GitClientRepository(REMOTE, batch, GitClientOptions.defaults())
                .push(List.of(main, topic), true, out -> { });
        assertThat(batch.session.output.ascii()).contains("\0report-status atomic\n");
    }

    @Test
    void rejectsBlankUnpackStatus() {
        for (String status : new String[] {"", "   "}) {
            RecordingTransport transport = new RecordingTransport(concat(
                    advertisement("report-status"),
                    packet("unpack " + status + "\n"),
                    packet("ok refs/heads/main\n"), flush()));
            GitReceivePackRequest request = new GitReceivePackRequest(
                    List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                    output -> { });

            var result = push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
            assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.REPORT_STATUS);
            assertThat(transport.session.closed).isTrue();
        }
    }

    @Test
    void preservesUnpackFailureReasonAsDomainResult() {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("report-status"),
                packet("unpack insufficient disk space\n"),
                packet("ng refs/heads/main unpacker error\n"), flush()));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                output -> { });

        var result = push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        assertThat(success(result).accepted()).isFalse();
        assertThat(success(result).unpackStatus()).isEqualTo("insufficient disk space");
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void acceptsPushStatusWithInterleavedSideBandProgress() {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("report-status side-band-64k"),
                sideBandPacket(1, packet("unpack ok\n")),
                sideBandPacket(2, "counting objects\n".getBytes(StandardCharsets.UTF_8)),
                sideBandPacket(1, concat(packet("ok refs/heads/main\n"), flush())),
                flush()));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                output -> { });

        var result = push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        assertThat(success(result).accepted()).isTrue();
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void rejectsMalformedNestedStatusPackets() {
        byte[] complete = concat(packet("unpack ok\n"), packet("ok refs/heads/main\n"));
        for (byte[] report : new byte[][]{
                "zzzz".getBytes(StandardCharsets.US_ASCII),
                "0003".getBytes(StandardCharsets.US_ASCII),
                "0001".getBytes(StandardCharsets.US_ASCII),
                "0008ab".getBytes(StandardCharsets.US_ASCII),
                complete,
                concat(complete, flush(), new byte[]{42})}) {
            RecordingTransport transport = new RecordingTransport(concat(
                    advertisement("report-status side-band-64k"), sideBandPacket(1, report), flush()));
            GitReceivePackRequest request = new GitReceivePackRequest(
                    List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                    output -> { });

            var result = push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
            assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.REPORT_STATUS);
            assertThat(transport.session.closed).isTrue();
        }
    }

    @Test
    void rejectsUnknownPushStatusSideBandChannels() {
        for (int channel : new int[] {0, 4, 255}) {
            RecordingTransport transport = new RecordingTransport(concat(
                    advertisement("report-status side-band-64k"),
                    sideBandPacket(channel, new byte[] {42}),
                    sideBandPacket(1, concat(
                            packet("unpack ok\n"), packet("ok refs/heads/main\n"), flush())),
                    flush()));
            GitReceivePackRequest request = new GitReceivePackRequest(
                    List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                    output -> { });

            var result = push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

            assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.MALFORMED_RESPONSE);
            assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.REPORT_STATUS);
            assertThat(transport.session.closed).isTrue();
        }
    }

    @Test
    void reportsFatalPushStatusSideBandError() {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("report-status side-band-64k"),
                sideBandPacket(3, "remote failure\n".getBytes(StandardCharsets.UTF_8)),
                flush()));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(OLD_ID, NEW_ID, "refs/heads/main")),
                output -> { });

        var result = push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.SIDE_BAND_ERROR);
        assertThat(failure(result).phase()).isEqualTo(GitClientFailure.Phase.REPORT_STATUS);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void rejectsPushStatusWithoutAStatusForEverySentCommand() {
        assertMalformedPushStatus(packet("unpack ok\n"));
        assertMalformedPushStatus(concat(
                packet("unpack ok\n"),
                packet("ok refs/heads/other\n")));
        assertMalformedPushStatus(concat(
                packet("unpack ok\n"),
                packet("ok refs/heads/main\n"),
                packet("ok refs/heads/main\n")));
    }

    @Test
    void preservesUncheckedProgressCallbackFailureAndClosesSession() {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("side-band-64k"),
                packet("NAK\n"),
                sideBandPacket(2, "progress\n".getBytes(StandardCharsets.UTF_8)),
                flush()));
        GitUploadPackRequest<Long> request = new GitUploadPackRequest<>(
                List.of(OLD_ID),
                List.of(),
                input -> input.newInputStream().transferTo(java.io.OutputStream.nullOutputStream()),
                ignored -> {
                    throw new IllegalStateException("progress callback failed");
                });

        assertThatThrownBy(() -> fetch(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("progress callback failed");
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void reportsReadTransportErrorAsTransportFailure() {
        FailingReadTransport transport = new FailingReadTransport();

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        assertThat(failure(result).kind()).isEqualTo(
                GitClientFailure.Kind.TRANSPORT_UNAVAILABLE);
        assertThat(failure(result).phase()).isEqualTo(
                GitClientFailure.Phase.ADVERTISEMENT);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void reportsCloseFailureAfterSuccessfulExchange() {
        IOException closeFailure = new IOException("close failed");
        ClosingFailureTransport transport = new ClosingFailureTransport(
                advertisement(""), closeFailure);

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        GitClientFailure failure = failure(result);
        assertThat(failure.kind()).isEqualTo(GitClientFailure.Kind.TRANSPORT_UNAVAILABLE);
        assertThat(failure.phase()).isEqualTo(GitClientFailure.Phase.CLOSE);
        assertThat(failure.cause()).isSameAs(closeFailure);
    }

    @Test
    void suppressesCloseFailureOnPrimaryTransportFailure() {
        IOException readFailure = new IOException("read failed");
        IOException closeFailure = new IOException("close failed");
        ClosingFailureTransport transport = new ClosingFailureTransport(
                new BufferedByteInputV2(new java.io.InputStream() {

                    @Override
                    public int read() throws IOException {
                        throw readFailure;
                    }
                }),
                closeFailure);

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, GitClientOptions.defaults())
                        .discover(InitialRequestService.UPLOAD_PACK);

        GitClientFailure failure = failure(result);
        assertThat(failure.kind()).isEqualTo(GitClientFailure.Kind.TRANSPORT_UNAVAILABLE);
        assertThat(failure.phase()).isEqualTo(GitClientFailure.Phase.ADVERTISEMENT);
        assertThat(failure.cause()).isSameAs(readFailure);
        assertThat(readFailure.getSuppressed()).containsExactly(closeFailure);
    }

    @Test
    void rejectsPushPackThatExceedsConfiguredLimit() {
        RecordingTransport transport = new RecordingTransport(
                advertisement("report-status"));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(
                        OLD_ID, NEW_ID, "refs/heads/main")),
                output -> output.write(repeated((byte) 'p', 11)));
        GitClientOptions options = new GitClientOptions(
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                10);

        GitClientResult<GitReceivePackResult> result =
                push(new GitClientRepository(REMOTE, transport, options), request);

        assertThat(failure(result).kind()).isEqualTo(
                GitClientFailure.Kind.PACK_SIZE_LIMIT_EXCEEDED);
        assertThat(failure(result).phase()).isEqualTo(
                GitClientFailure.Phase.PACK_TRANSFER);
        assertThat(transport.session.closed).isTrue();
    }

    @Test
    void timeoutClosesBlockedTransportSession() throws Exception {
        BlockingTransport transport = new BlockingTransport();
        GitClientOptions options = new GitClientOptions(
                Duration.ofMillis(5),
                Duration.ofMillis(5),
                Duration.ofMillis(5),
                Duration.ofMillis(50),
                1024);

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, options).discover(InitialRequestService.UPLOAD_PACK);

        assertThat(failure(result).kind())
                .isEqualTo(GitClientFailure.Kind.TIMEOUT);
        assertThat(transport.opened.await(1, TimeUnit.SECONDS)).isTrue();
        // The session is closed off the caller's thread, so the timeout does not wait for it.
        assertThat(transport.session.close.await(1, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void timeoutClosesSessionOpenedAfterCancellation() throws Exception {
        LateOpeningTransport transport = new LateOpeningTransport();
        GitClientOptions options = new GitClientOptions(
                Duration.ofMillis(5),
                Duration.ofMillis(5),
                Duration.ofMillis(5),
                Duration.ofMillis(50),
                1024);

        GitClientResult<GitRemoteAdvertisement> result =
                new GitClientRepository(REMOTE, transport, options).discover(InitialRequestService.UPLOAD_PACK);

        assertThat(failure(result).kind()).isEqualTo(GitClientFailure.Kind.TIMEOUT);
        assertThat(transport.openStarted.await(1, TimeUnit.SECONDS)).isTrue();
        transport.allowOpen.countDown();
        assertThat(transport.session.closed.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(transport.session.usedByProtocol).isFalse();
    }

    private static void assertMalformedPushStatus(byte[] report) {
        RecordingTransport transport = new RecordingTransport(concat(
                advertisement("report-status"), report, flush()));
        GitReceivePackRequest request = new GitReceivePackRequest(
                List.of(new GitReceivePackRequest.Command(
                        OLD_ID, NEW_ID, "refs/heads/main")),
                output -> { });

        GitClientResult<GitReceivePackResult> result =
                push(new GitClientRepository(REMOTE, transport, GitClientOptions.defaults()), request);

        assertThat(failure(result).kind()).isEqualTo(
                GitClientFailure.Kind.MALFORMED_RESPONSE);
        assertThat(failure(result).phase()).isEqualTo(
                GitClientFailure.Phase.REPORT_STATUS);
    }

    @SuppressWarnings("unchecked")
    private static <T> T success(GitClientResult<T> result) {
        assertThat(result).isInstanceOf(GitClientResult.Success.class);
        return ((GitClientResult.Success<T>) result).value();
    }

    @SuppressWarnings("unchecked")
    private static <T> GitClientFailure failure(GitClientResult<T> result) {
        assertThat(result).isInstanceOf(GitClientResult.Failed.class);
        return ((GitClientResult.Failed<T>) result).failure();
    }

    private static byte[] advertisement(String capabilities) {
        return concat(
                packet(OLD_ID + " refs/heads/main\0" + capabilities + "\n"),
                flush());
    }

    private static byte[] pushStatusResponse(boolean sideBand, byte[] report) {
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        response.writeBytes(advertisement("report-status" + (sideBand ? " side-band-64k" : "")));
        if (sideBand) {
            for (int offset = 0; offset < report.length; offset += 8191) {
                response.writeBytes(sideBandPacket(1,
                        Arrays.copyOfRange(report, offset, Math.min(offset + 8191, report.length))));
            }
            response.writeBytes(flush());
        } else {
            response.writeBytes(report);
        }
        return response.toByteArray();
    }

    private static byte[] sideBandPacket(int channel, byte[] data) {
        byte[] payload = new byte[data.length + 1];
        payload[0] = (byte) channel;
        System.arraycopy(data, 0, payload, 1, data.length);
        return packet(payload);
    }

    private static byte[] packet(String payload) {
        return packet(payload.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] packet(byte[] payload) {
        byte[] header = "%04x".formatted(payload.length + 4)
                .getBytes(StandardCharsets.US_ASCII);
        return concat(header, payload);
    }

    private static byte[] flush() {
        return "0000".getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] repeated(byte value, int count) {
        byte[] bytes = new byte[count];
        Arrays.fill(bytes, value);
        return bytes;
    }

    private static byte[] concat(byte[]... chunks) {
        int size = 0;
        for (byte[] chunk : chunks) {
            size += chunk.length;
        }
        byte[] result = new byte[size];
        int offset = 0;
        for (byte[] chunk : chunks) {
            System.arraycopy(chunk, 0, result, offset, chunk.length);
            offset += chunk.length;
        }
        return result;
    }

    private static final class RecordingTransport implements GitClientTransport {
        private int opens;
        private final RecordingSession session;
        private InitialRequestService service;
        private boolean openedOnVirtualThread;

        private RecordingTransport(byte[] input) {
            session = new RecordingSession(fragmentedInput(input));
        }

        @Override
        public GitClientTransportSession open(
                InitialRequestService service,
                URI remoteUri,
                GitClientOptions options) {
            this.service = service;
            opens++;
            openedOnVirtualThread = Thread.currentThread().isVirtual();
            return session;
        }
    }

    private static final class BlockingTransport implements GitClientTransport {
        private final CountDownLatch opened = new CountDownLatch(1);
        private final BlockingSession session = new BlockingSession();

        @Override
        public GitClientTransportSession open(
                InitialRequestService service,
                URI remoteUri,
                GitClientOptions options) {
            opened.countDown();
            return session;
        }
    }

    private static final class LateOpeningTransport implements GitClientTransport {
        private final CountDownLatch openStarted = new CountDownLatch(1);
        private final CountDownLatch allowOpen = new CountDownLatch(1);
        private final LateOpeningSession session = new LateOpeningSession();

        @Override
        public GitClientTransportSession open(
                InitialRequestService service,
                URI remoteUri,
                GitClientOptions options) {
            openStarted.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    allowOpen.await();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            return session;
        }
    }

    private static final class FailingReadTransport implements GitClientTransport {
        private final RecordingSession session = new RecordingSession(
                new BufferedByteInputV2(new java.io.InputStream() {

                    @Override
                    public int read() throws IOException {
                        throw new IOException("connection reset");
                    }
                }));

        @Override
        public GitClientTransportSession open(
                InitialRequestService service,
                URI remoteUri,
                GitClientOptions options) {
            return session;
        }
    }

    private static final class ClosingFailureTransport implements GitClientTransport {
        private final ClosingFailureSession session;

        private ClosingFailureTransport(
                byte[] input,
                IOException closeFailure) {
            this(fragmentedInput(input), closeFailure);
        }

        private ClosingFailureTransport(
                BufferedByteInputV2 input,
                IOException closeFailure) {
            session = new ClosingFailureSession(input, closeFailure);
        }

        @Override
        public GitClientTransportSession open(
                InitialRequestService service,
                URI remoteUri,
                GitClientOptions options) {
            return session;
        }
    }

    private static final class ClosingFailureSession implements GitClientTransportSession {
        private final BufferedByteInputV2 input;
        private final IOException closeFailure;

        private ClosingFailureSession(
                BufferedByteInputV2 input,
                IOException closeFailure) {
            this.input = input;
            this.closeFailure = closeFailure;
        }

        @Override
        public BufferedByteInputV2 input() {
            return input;
        }

        @Override
        public BufferedByteOutput output() {
            return new RecordingOutput();
        }

        @Override
        public void close() throws IOException {
            throw closeFailure;
        }
    }

    private static final class RecordingSession
            implements GitClientTransportSession {
        private final BufferedByteInputV2 input;
        private final RecordingOutput output = new RecordingOutput();
        private volatile boolean closed;

        private RecordingSession(BufferedByteInputV2 input) {
            this.input = input;
        }

        @Override
        public BufferedByteInputV2 input() {
            return input;
        }

        @Override
        public BufferedByteOutput output() {
            return output;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static final class BlockingSession
            implements GitClientTransportSession {
        private final CountDownLatch close = new CountDownLatch(1);
        private volatile boolean closed;

        @Override
        public BufferedByteInputV2 input() {
            return new BufferedByteInputV2(new java.io.InputStream() {

                @Override
                public int read() throws IOException {
                    try {
                        close.await();
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", error);
                    }
                    throw new EOFException();
                }
            });
        }

        @Override
        public BufferedByteOutput output() {
            return new RecordingOutput();
        }

        @Override
        public void close() {
            closed = true;
            close.countDown();
        }
    }

    private static final class LateOpeningSession
            implements GitClientTransportSession {
        private final CountDownLatch closed = new CountDownLatch(1);
        private volatile boolean usedByProtocol;

        @Override
        public BufferedByteInputV2 input() {
            usedByProtocol = true;
            throw new AssertionError("session must close before use");
        }

        @Override
        public BufferedByteOutput output() {
            usedByProtocol = true;
            throw new AssertionError("session must close before use");
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }

    private static BufferedByteInputV2 fragmentedInput(byte[] bytes) {
        return new BufferedByteInputV2(new java.io.ByteArrayInputStream(bytes) {
            @Override
            public synchronized int read(byte[] target, int offset, int length) {
                return super.read(target, offset, Math.min(3, length));
            }
        });
    }

    private static final class RecordingOutput implements BufferedByteOutput {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        @Override
        public void write(ByteBuf buffer) {
            byte[] chunk = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), chunk);
            bytes.writeBytes(chunk);
        }

        @Override
        public void flush() {
        }

        private byte[] bytes() {
            return bytes.toByteArray();
        }

        private String ascii() {
            return bytes.toString(StandardCharsets.US_ASCII);
        }
    }
}
