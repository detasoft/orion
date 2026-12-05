package pro.deta.orion.agent.protocol;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.nio.ByteBuffer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class AgentProtocolCodecTest {
    private static final AgentProtocolLimits LIMITS = AgentProtocolLimits.defaults();
    private static final AgentProtocolCodec CODEC = new AgentProtocolCodec(LIMITS);
    private static final AgentLabel AGENT_LABEL = new AgentLabel("agent-01KABC");
    private static final AgentInstanceId INSTANCE_ID = new AgentInstanceId(
            UUID.fromString("12345678-1234-5678-90ab-cdef01234567"));
    private static final SessionId SESSION_ID = new SessionId("session-01KDEF");
    private static final CommandId COMMAND_ID = new CommandId("command-01KGHI");

    @ParameterizedTest
    @MethodSource("knownMessages")
    void roundTripsEveryKnownMessage(AgentMessage message) throws Exception {
        assertThat(CODEC.decode(CODEC.encode(message))).isEqualTo(message);
    }

    @Test
    void labelsUseExactCaseSensitiveEqualityAndOneBoundedAsciiSyntax() {
        assertThat(new AgentLabel("Build.worker-1:primary")).isEqualTo(new AgentLabel("Build.worker-1:primary"));
        assertThat(new AgentLabel("Build")).isNotEqualTo(new AgentLabel("build"));
        assertThat(new AgentLabel("a".repeat(128)).value()).hasSize(128);
        for (String invalid : List.of("", " leading", "trailing ", "-worker", "a/b", "é", "a".repeat(129))) {
            assertThatThrownBy(() -> new AgentLabel(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void ignoresFutureFieldsInKnownMessageAndNestedStructures() throws Exception {
        AgentMessage.Hello expected = authenticatedHello(
                authentication(AgentAuthentication.Kind.LAUNCH_PERMIT, 32));
        byte[] hello = CODEC.encode(expected);
        byte[] futureTail = Hex.parse("d82a9f01ff");
        byte[] withTail = java.util.Arrays.copyOf(hello, hello.length + futureTail.length);
        withTail[0] = (byte) ((hello[0] & 0xff) + 1);
        System.arraycopy(futureTail, 0, withTail, hello.length, futureTail.length);

        assertThat(CODEC.decode(withTail)).isEqualTo(expected);
    }

    @Test
    void preservesUnknownMessageItemExactly() throws Exception {
        byte[] encoded = Hex.parse("83197ffe4200ff66667574757265");

        AgentMessage decoded = CODEC.decode(encoded);

        assertThat(decoded).isEqualTo(new AgentMessage.Unknown(0x7ffe, ProtocolBytes.copyOf(encoded)));
        assertThat(CODEC.encode(decoded)).containsExactly(encoded);
    }

    @Test
    void decodesKnownAndUnknownMessagesFromBoundedRanges() throws Exception {
        AgentMessage known = new AgentMessage.SessionSync(SESSION_ID, Optional.of(new EventId(9)));
        byte[] knownEncoded = CODEC.encode(known);
        byte[] unknownEncoded = Hex.parse("83197ffe4200ff66667574757265");

        assertThat(decodeRange(knownEncoded)).isEqualTo(known);
        assertThat(decodeRange(unknownEncoded))
                .isEqualTo(new AgentMessage.Unknown(0x7ffe, ProtocolBytes.copyOf(unknownEncoded)));
    }

    @Test
    void leavesUnknownMessagePayloadOpaqueToKnownFieldLimits() throws Exception {
        byte[] encoded = Hex.parse("82197ffe450102030405");
        AgentProtocolCodec codec = new AgentProtocolCodec(
                new AgentProtocolLimits(64, 8, 4, 4, 8));

        AgentMessage decoded = codec.decode(encoded);

        assertThat(decoded).isEqualTo(new AgentMessage.Unknown(0x7ffe, ProtocolBytes.copyOf(encoded)));
        assertThat(codec.encode(decoded)).containsExactly(encoded);
    }

    @Test
    void skipsKnownMessageTailWithoutApplyingVersionOneFieldLimits() throws Exception {
        byte[] encoded = Hex.parse("82198002450102030405");
        AgentProtocolCodec codec = new AgentProtocolCodec(
                new AgentProtocolLimits(64, 8, 4, 4, 8));

        assertThat(codec.decode(encoded)).isEqualTo(new AgentMessage.RequestSessionList());
    }

    @Test
    void incrementallyDecodesMessagesAcrossEveryByteBoundary() throws Exception {
        List<AgentMessage> expected = List.of(
                hello(Map.of("pty", "true")),
                new AgentMessage.SessionOpen(
                        SESSION_ID,
                        Optional.of(new EventId(3)),
                        Optional.of(new EventId(9)),
                        AgentMessage.SessionState.RUNNING),
                new AgentMessage.SessionSync(SESSION_ID, Optional.of(new EventId(7))));
        byte[] sequence = concatenate(expected);
        AgentProtocolDecoder decoder = new AgentProtocolDecoder(LIMITS);
        List<AgentMessage> actual = new ArrayList<>();

        for (byte value : sequence) {
            addDecoded(actual, decoder.accept(ByteBuffer.wrap(new byte[]{value})));
        }

        assertThat(actual).containsExactlyElementsOf(expected);
        assertThat(decoder.pendingBytes()).isZero();
    }

    @Test
    void waitsForPartialItemAndRejectsMalformedCbor() throws Exception {
        AgentProtocolDecoder decoder = new AgentProtocolDecoder(LIMITS);
        byte[] encoded = CODEC.encode(new AgentMessage.RequestSessionList());

        byte[] partial = java.util.Arrays.copyOf(encoded, encoded.length - 1);
        assertThat(decoder.accept(ByteBuffer.wrap(partial)).outcomes())
                .isEmpty();
        assertThat(decoder.pendingBytes()).isEqualTo(encoded.length - 1);
        SequenceDecodeResult<AgentMessageRecord> complete = decoder.accept(
                ByteBuffer.wrap(new byte[]{encoded[encoded.length - 1]}));
        assertThat(complete.outcomes()).containsExactly(
                new SequenceDecodeResult.Decoded<>(new AgentMessageRecord(
                        new AgentMessage.RequestSessionList(), ProtocolBytes.copyOf(encoded))));

        assertThat(decoder.accept(ByteBuffer.wrap(new byte[]{(byte) 0xff})).terminalIssue())
                .get()
                .extracting(issue -> issue.exception().reason())
                .isEqualTo(AgentProtocolException.Reason.MALFORMED_CBOR);
    }

    @Test
    void rejectsEstablishedCommandWithoutServerSequence() throws Exception {
        CborWriter writer = new CborWriter(LIMITS);
        writer.array(5);
        writer.unsigned(AgentMessageType.RESIZE.code());
        writer.text(COMMAND_ID.value());
        writer.text(SESSION_ID.value());
        writer.unsigned(80);
        writer.unsigned(24);
        byte[] encoded = writer.toByteArray();

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decode(encoded))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.MISSING_FIELD);
    }

    @Test
    void preservesUnsignedServerSequenceAndRejectsReservedValues() throws Exception {
        AgentMessage.Resize resize = new AgentMessage.Resize(
                COMMAND_ID, SESSION_ID, 80, 24, Long.MIN_VALUE);

        assertThat(CODEC.decode(CODEC.encode(resize))).isEqualTo(resize);
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AgentMessage.Resize(COMMAND_ID, SESSION_ID, 80, 24, 0));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AgentMessage.Resize(COMMAND_ID, SESSION_ID, 80, 24, -1));
    }

    @Test
    void rejectsUnsupportedNegotiatedVersions() throws Exception {
        byte[] encoded = CODEC.encode(hello(Map.of()));
        encoded[2] = 2;

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decode(encoded))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.UNSUPPORTED_VERSION);
    }

    @Test
    void enforcesConfiguredBinaryAndCollectionLimits() {
        AgentProtocolLimits limits = new AgentProtocolLimits(256, 2, 64, 4, 16);
        AgentProtocolCodec codec = new AgentProtocolCodec(limits);
        AgentMessage.Input input = new AgentMessage.Input(
                COMMAND_ID,
                SESSION_ID,
                UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                ProtocolBytes.copyOf(new byte[]{1, 2, 3, 4, 5}),
                7);

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> codec.encode(input))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> codec.encode(new AgentMessage.SessionList(List.of(
                        session("a"), session("b"), session("c")))))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
    }

    @Test
    void journalLimitsDoNotWidenAgentProtocolCodecFrames() {
        AgentProtocolLimits limits = AgentProtocolLimits.journalDefaults();
        byte[] oversized = oversizedUnknownAgentMessage();

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> new AgentProtocolCodec(limits).decode(oversized))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
        assertThat(limits.maxFrameBytes()).isEqualTo(AgentProtocolLimits.DEFAULT_MAX_FRAME_BYTES);
    }

    @Test
    void journalLimitsDoNotWidenIncrementalAgentProtocolFrames() {
        SequenceDecodeResult<AgentMessageRecord> result = new AgentProtocolDecoder(
                AgentProtocolLimits.journalDefaults()).accept(ByteBuffer.wrap(oversizedUnknownAgentMessage()));

        assertThat(result.outcomes()).isEmpty();
        assertThat(result.terminalIssue())
                .get()
                .extracting(issue -> issue.exception().reason())
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
    }

    @Test
    void mapEncodingIsCanonical() throws Exception {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("z-last", "2");
        first.put("a-first", "1");
        Map<String, String> second = new LinkedHashMap<>();
        second.put("a-first", "1");
        second.put("z-last", "2");

        assertThat(CODEC.encode(hello(first))).containsExactly(CODEC.encode(hello(second)));
    }

    @Test
    void freezesMessageTypeAllocationAndDirections() {
        assertThat(AgentMessageType.HELLO.code()).isEqualTo(0x0001);
        assertThat(AgentMessageType.SESSION_LIST.code()).isEqualTo(0x0006);
        assertThat(AgentMessageType.SESSION_OPEN.code()).isEqualTo(0x0010);
        assertThat(AgentMessageType.WELCOME.code()).isEqualTo(0x8001);
        assertThat(AgentMessageType.REQUEST_SESSION_LIST.code()).isEqualTo(0x8002);
        assertThat(AgentMessageType.START_SESSION.code()).isEqualTo(0x8100);
        assertThat(AgentMessageType.SESSION_SYNC.code()).isEqualTo(0x8110);
        assertThat(AgentMessageType.SESSION_OPEN.direction())
                .isEqualTo(AgentMessageType.Direction.AGENT_TO_SERVER);
        assertThat(AgentMessageType.SESSION_SYNC.direction())
                .isEqualTo(AgentMessageType.Direction.SERVER_TO_AGENT);
    }

    @Test
    void eventIdSupportsTheFullUnsignedRange() {
        EventId maximum = EventId.fromUnsigned(new java.math.BigInteger("18446744073709551615"));

        assertThat(maximum.value()).isEqualTo(-1L);
        assertThat(maximum.toUnsignedBigInteger()).isEqualTo(new java.math.BigInteger("18446744073709551615"));
        assertThat(maximum).isGreaterThan(new EventId(Long.MAX_VALUE));
    }

    @Test
    void protocolBytesAreDefensiveAndContentComparable() {
        byte[] source = new byte[]{1, 2, 3};
        ProtocolBytes bytes = ProtocolBytes.copyOf(source);
        source[0] = 9;
        byte[] returned = bytes.toByteArray();
        returned[1] = 9;

        assertThat(bytes).isEqualTo(ProtocolBytes.copyOf(new byte[]{1, 2, 3}));
        assertThat(bytes.toByteArray()).containsExactly(1, 2, 3);
        assertThat(bytes.toString()).isEqualTo("ProtocolBytes[size=3]");
    }

    @Test
    void roundTripsLaunchPermitAndReconnectAuthenticationTails() throws Exception {
        AgentAuthentication authentication = authentication(AgentAuthentication.Kind.LAUNCH_PERMIT, 32);
        AgentMessage.Hello hello = authenticatedHello(authentication);
        AgentMessage.Welcome welcome = new AgentMessage.Welcome(
                AgentProtocolVersion.CURRENT,
                JournalFormatVersion.CURRENT,
                new ConnectionId("connection-01KJKL"),
                Map.of("heartbeatMillis", "10000"),
                Optional.of(ProtocolBytes.copyOf(new byte[32])));

        assertThat(CODEC.decode(CODEC.encode(hello))).isEqualTo(hello);
        assertThat(CODEC.decode(CODEC.encode(welcome))).isEqualTo(welcome);
        AgentMessage.Hello reconnect = authenticatedHello(
                authentication(AgentAuthentication.Kind.RECONNECT_TOKEN, 512));
        assertThat(CODEC.decode(CODEC.encode(reconnect))).isEqualTo(reconnect);
    }

    @Test
    void acceptsBothAuthenticationKindsAndCredentialBounds() {
        assertThat(authentication(AgentAuthentication.Kind.LAUNCH_PERMIT, 32).credential().size()).isEqualTo(32);
        assertThat(authentication(AgentAuthentication.Kind.RECONNECT_TOKEN, 512).credential().size()).isEqualTo(512);

        assertThatIllegalArgumentException().isThrownBy(() -> new AgentGeneration(0));
        assertThatIllegalArgumentException().isThrownBy(() -> new AgentGeneration(-1));
        assertThatIllegalArgumentException().isThrownBy(() -> authentication(
                AgentAuthentication.Kind.LAUNCH_PERMIT, 31));
        assertThatIllegalArgumentException().isThrownBy(() -> authentication(
                AgentAuthentication.Kind.RECONNECT_TOKEN, 513));
        assertThatIllegalArgumentException().isThrownBy(() -> new AgentMessage.Welcome(
                AgentProtocolVersion.CURRENT,
                JournalFormatVersion.CURRENT,
                new ConnectionId("connection-1"),
                Map.of(),
                Optional.of(ProtocolBytes.copyOf(new byte[31]))));
    }

    @Test
    void rejectsPartiallyPresentHelloAuthenticationTail() throws Exception {
        byte[] legacy = CODEC.encode(hello(Map.of()));
        byte[] partial = java.util.Arrays.copyOf(legacy, legacy.length + 1);
        partial[0] = (byte) 0x89;
        partial[legacy.length] = 7;

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decode(partial))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.MISSING_FIELD);
    }

    private static Stream<AgentMessage> knownMessages() {
        MachineInfo machine = new MachineInfo("worker-1", "linux", "aarch64");
        SessionDescriptor running = new SessionDescriptor(
                SESSION_ID,
                AgentMessage.SessionState.RUNNING,
                Optional.of(new EventId(4)),
                Optional.of(new EventId(12)),
                "connected");

        return Stream.of(
                hello(Map.of("pty", "true", "landlock", "4")),
                new AgentMessage.Welcome(
                        AgentProtocolVersion.CURRENT,
                        JournalFormatVersion.CURRENT,
                        new ConnectionId("connection-01KJKL"),
                        Map.of("heartbeatMillis", "10000")),
                new AgentMessage.Heartbeat(AGENT_LABEL, INSTANCE_ID, 1_788_250_000_000L),
                new AgentMessage.AgentStatus(
                        AGENT_LABEL,
                        INSTANCE_ID,
                        "1.0.0",
                        machine,
                        3,
                        Map.of("cpuPercent", "12.5", "memoryAvailableBytes", "4096"),
                        Map.of("pty", "true")),
                new AgentMessage.SessionStatus(running),
                new AgentMessage.CommandResult(
                        COMMAND_ID,
                        Optional.of(SESSION_ID),
                        AgentMessage.CommandOutcome.SUCCEEDED,
                        "accepted"),
                new AgentMessage.SessionList(List.of(running)),
                new AgentMessage.RequestSessionList(),
                new AgentMessage.StartSession(
                        COMMAND_ID,
                        SESSION_ID,
                        Optional.of(new WorkspaceId("workspace-01KMNO")),
                        List.of("/bin/bash", "-l"),
                        "/workspace",
                        Map.of("TERM", "xterm-256color"),
                        120,
                        40,
                        "landlock-strict",
                        "native"),
                new AgentMessage.Input(
                        COMMAND_ID,
                        SESSION_ID,
                        UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
                        ProtocolBytes.copyOf(new byte[]{'p', 'w', 'd', '\r'}),
                        1),
                new AgentMessage.Resize(COMMAND_ID, SESSION_ID, 160, 48, 2),
                new AgentMessage.Signal(COMMAND_ID, SESSION_ID, AgentMessage.SignalKind.INTERRUPT, -1, 3),
                new AgentMessage.Signal(COMMAND_ID, SESSION_ID, AgentMessage.SignalKind.PLATFORM, 9, 4),
                new AgentMessage.Terminate(
                        COMMAND_ID, SESSION_ID, AgentMessage.TerminationMode.GRACEFUL, 5),
                new AgentMessage.SessionOpen(
                        SESSION_ID,
                        Optional.of(new EventId(4)),
                        Optional.of(new EventId(12)),
                        AgentMessage.SessionState.RUNNING),
                new AgentMessage.SessionOpen(
                        new SessionId("empty-session"),
                        Optional.empty(),
                        Optional.empty(),
                        AgentMessage.SessionState.STARTING),
                new AgentMessage.SessionSync(SESSION_ID, Optional.of(new EventId(11))),
                new AgentMessage.SessionSync(new SessionId("new-session"), Optional.empty()));
    }

    private static AgentMessage.Hello hello(Map<String, String> capabilities) {
        return new AgentMessage.Hello(
                AgentProtocolVersion.CURRENT,
                JournalFormatVersion.CURRENT,
                AGENT_LABEL,
                INSTANCE_ID,
                "1.0.0",
                new MachineInfo("worker-1", "linux", "aarch64"),
                capabilities);
    }

    private static AgentMessage.Hello authenticatedHello(AgentAuthentication authentication) {
        return new AgentMessage.Hello(
                AgentProtocolVersion.CURRENT,
                JournalFormatVersion.CURRENT,
                AGENT_LABEL,
                INSTANCE_ID,
                "1.0.0",
                new MachineInfo("worker-1", "linux", "aarch64"),
                Map.of(),
                Optional.of(authentication));
    }

    private static AgentAuthentication authentication(AgentAuthentication.Kind kind, int credentialSize) {
        return new AgentAuthentication(
                new AgentGeneration(7),
                new AgentLaunchId(UUID.fromString("10010203-0405-0607-0809-0a0b0c0d0e0f")),
                kind,
                ProtocolBytes.copyOf(new byte[credentialSize]));
    }

    private static SessionDescriptor session(String id) {
        return new SessionDescriptor(
                new SessionId(id),
                AgentMessage.SessionState.RUNNING,
                Optional.empty(),
                Optional.empty(),
                "");
    }

    private static byte[] oversizedUnknownAgentMessage() {
        int payloadBytes = AgentProtocolLimits.DEFAULT_MAX_FRAME_BYTES;
        ByteBuffer encoded = ByteBuffer.allocate(payloadBytes + 9);
        encoded.put((byte) 0x82);
        encoded.put((byte) 0x19).putShort((short) 0x7ffe);
        encoded.put((byte) 0x5a).putInt(payloadBytes);
        return encoded.array();
    }

    private static byte[] concatenate(List<AgentMessage> messages) throws AgentProtocolException {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        for (AgentMessage message : messages) {
            output.writeBytes(CODEC.encode(message));
        }
        return output.toByteArray();
    }

    private static void addDecoded(
            List<AgentMessage> messages, SequenceDecodeResult<AgentMessageRecord> result) {
        for (SequenceDecodeResult.Outcome<AgentMessageRecord> outcome : result.outcomes()) {
            if (outcome instanceof SequenceDecodeResult.Decoded<AgentMessageRecord> decoded) {
                messages.add(decoded.value().message());
            }
        }
    }

    private static AgentMessage decodeRange(byte[] encoded) throws AgentProtocolException {
        byte[] surrounded = new byte[encoded.length + 2];
        surrounded[0] = (byte) 0xff;
        System.arraycopy(encoded, 0, surrounded, 1, encoded.length);
        surrounded[surrounded.length - 1] = (byte) 0xff;
        return CODEC.decode(surrounded, 1, surrounded.length - 1);
    }
}
