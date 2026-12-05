package pro.deta.orion.agent.protocol;

import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class SessionEventCodecTest {
    private static final int SESSION_HOST_MAX_START_DIAGNOSTIC_BYTES = 1024 * 1024;
    private static final AgentProtocolLimits LIMITS = AgentProtocolLimits.defaults();
    private static final SessionEventCodec CODEC = new SessionEventCodec(LIMITS);

    @Test
    void projectsEmptyPtyClosedAndPreservesFutureRecordFields() throws Exception {
        byte[] encoded = CODEC.encodeOpaque(new EventId(7), SessionEventType.PTY_CLOSED,
                ProtocolBytes.copyOf(new byte[]{(byte) 0x80}),
                List.of(ProtocolBytes.copyOf(new byte[]{1})));
        SessionEventRecord event = CODEC.decode(encoded);

        assertThat(CODEC.decodeKnownPayload(event)).contains(new SessionEventPayload.PtyClosed());
        assertThat(event.trailingFieldCount()).isOne();
        assertThat(event.encodedRecord().toByteArray()).containsExactly(encoded);
    }

    @Test
    void rejectsPtyClosedWithNonArrayPayload() throws Exception {
        byte[] encoded = CODEC.encodeOpaque(new EventId(7), SessionEventType.PTY_CLOSED,
                ProtocolBytes.copyOf(new byte[]{0x40}), List.of());
        SessionEventRecord event = CODEC.decode(encoded);

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decodeKnownPayload(event))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.INVALID_FIELD);
    }

    @Test
    void roundTripsRequiredEventPayloads() throws Exception {
        List<SessionEventPayload> payloads = List.of(
                new SessionEventPayload.HostWarning(1, "permission denied"),
                new SessionEventPayload.PtyOutput(ProtocolBytes.copyOf(new byte[]{0x1b, 0, (byte) 0xff})),
                new SessionEventPayload.PtyInput(
                        "pty-input:session-1",
                        ProtocolBytes.copyOf(new byte[]{0, (byte) 0xff})),
                new SessionEventPayload.PtyResize(180, 50),
                new SessionEventPayload.PtyClosed(),
                new SessionEventPayload.ProcessExited(-17),
                new SessionEventPayload.CommandResult(
                        SessionCommandSource.SERVER,
                        Long.MIN_VALUE,
                        ProtocolBytes.copyOf(new byte[]{(byte) 0x80}),
                        SessionCommandOutcome.SUCCEEDED,
                        ""),
                new SessionEventPayload.CommandResult(
                        SessionCommandSource.MANUAL,
                        Long.MIN_VALUE + 1,
                        ProtocolBytes.copyOf(new byte[]{2, 0, 0, 0, 0, 0, 0, 0}),
                        SessionCommandOutcome.FAILED,
                        "write failed"));

        for (int index = 0; index < payloads.size(); index++) {
            SessionEventPayload expected = payloads.get(index);
            SessionEventRecord record = CODEC.decode(CODEC.encode(new EventId(index + 1), expected));

            assertThat(record.eventId()).isEqualTo(new EventId(index + 1));
            assertThat(CODEC.decodeKnownPayload(record)).contains(expected);
            assertThat(record.trailingFieldCount()).isZero();
        }
    }

    @Test
    void retainsLargeEventWithOneOwnedBacking() throws Exception {
        SessionEventCodec codec = new SessionEventCodec(AgentProtocolLimits.journalDefaults());
        byte[] binary = new byte[1024 * 1024];
        Arrays.fill(binary, (byte) 0x5a);
        byte[] expectedPayload = ByteBuffer.allocate(binary.length + 5)
                .put((byte) 0x5a)
                .putInt(binary.length)
                .put(binary)
                .array();
        byte[] encoded = codec.encodeOpaque(
                new EventId(7),
                0x7ffe,
                ProtocolBytes.copyOf(expectedPayload),
                List.of());
        byte[] expectedRecord = Arrays.copyOf(encoded, encoded.length);
        for (int iteration = 0; iteration < 20; iteration++) {
            codec.decode(encoded);
        }
        com.sun.management.ThreadMXBean allocationBean = allocationBean();

        long before = allocationBean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        SessionEventRecord record = codec.decode(encoded);
        long allocated = allocationBean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;

        assertThat(allocated).isLessThan(2L * encoded.length);
        encoded[0] = 0;
        assertThat(record.encodedPayload().toByteArray()).containsExactly(expectedPayload);
        assertThat(record.encodedRecord().toByteArray()).containsExactly(expectedRecord);
        assertThat(record.encodedPayload()).isEqualTo(ProtocolBytes.copyOf(expectedPayload));
        assertThat(record.encodedPayload().hashCode())
                .isEqualTo(ProtocolBytes.copyOf(expectedPayload).hashCode());
        assertThat(record.encodedPayload().size()).isEqualTo(expectedPayload.length);
        assertThat(record.encodedPayload().toString())
                .isEqualTo("ProtocolBytes[size=" + expectedPayload.length + "]");

        byte[] exposedPayload = record.encodedPayload().toByteArray();
        byte[] exposedRecord = record.encodedRecord().toByteArray();
        exposedPayload[0] = 0;
        exposedRecord[0] = 0;
        assertThat(record.encodedPayload().toByteArray()).containsExactly(expectedPayload);
        assertThat(record.encodedRecord().toByteArray()).containsExactly(expectedRecord);
    }

    @Test
    void decodesLargeKnownPayloadWithoutPayloadPreparseCopy() throws Exception {
        SessionEventCodec codec = new SessionEventCodec(AgentProtocolLimits.journalDefaults());
        byte[] binary = new byte[1024 * 1024];
        Arrays.fill(binary, (byte) 0x5a);
        SessionEventRecord record = codec.decode(codec.encode(
                new EventId(8),
                new SessionEventPayload.PtyOutput(ProtocolBytes.copyOf(binary))));
        for (int iteration = 0; iteration < 20; iteration++) {
            codec.decodeKnownPayload(record);
        }
        com.sun.management.ThreadMXBean allocationBean = allocationBean();

        long before = allocationBean.getThreadAllocatedBytes(Thread.currentThread().threadId());
        Optional<SessionEventPayload> decoded = codec.decodeKnownPayload(record);
        long allocated = allocationBean.getThreadAllocatedBytes(Thread.currentThread().threadId()) - before;

        assertThat(allocated).isLessThan(4L * binary.length);
        assertThat(decoded).contains(
                new SessionEventPayload.PtyOutput(ProtocolBytes.copyOf(binary)));
    }

    @Test
    void rejectsBlankPtyInputId() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new SessionEventPayload.PtyInput(
                        " \t",
                        ProtocolBytes.copyOf(new byte[]{1})))
                .withMessage("ptyInputId must be 1-128 safe ASCII characters");
    }

    @Test
    void rejectsUnsafePtyInputId() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new SessionEventPayload.PtyInput(
                        "input identity",
                        ProtocolBytes.copyOf(new byte[]{1})))
                .withMessage("ptyInputId must be 1-128 safe ASCII characters");
    }

    @Test
    void decodesTheSharedSourceAwareCommandResultFixture() throws Exception {
        Path javaFixture = Path.of("protocol/fixtures/command-events-v1.hex");
        Path rustFixture = Path.of("../session-host/protocol/fixtures/command-events-v1.hex");
        assertThat(Files.readString(javaFixture)).isEqualTo(Files.readString(rustFixture));

        List<String> records = Files.readAllLines(javaFixture);
        SessionEventPayload.CommandResult server = (SessionEventPayload.CommandResult)
                CODEC.decodeKnownPayload(CODEC.decode(Hex.parse(records.get(0)))).orElseThrow();
        SessionEventPayload.CommandResult manual = (SessionEventPayload.CommandResult)
                CODEC.decodeKnownPayload(CODEC.decode(Hex.parse(records.get(1)))).orElseThrow();

        assertThat(server.source()).isEqualTo(SessionCommandSource.SERVER);
        assertThat(server.operationSequence()).isEqualTo(Long.MIN_VALUE);
        assertThat(server.outcome()).isEqualTo(SessionCommandOutcome.SUCCEEDED);
        assertThat(server.detail()).isEmpty();
        assertThat(manual.source()).isEqualTo(SessionCommandSource.MANUAL);
        assertThat(manual.operationSequence()).isEqualTo(Long.MIN_VALUE + 1);
        assertThat(manual.sourceEnvelope().toByteArray())
                .containsExactly(Hex.parse(
                        "0200000000000000f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff6563686f206d616e75616c0a"));
        assertThat(manual.outcome()).isEqualTo(SessionCommandOutcome.FAILED);
        assertThat(manual.detail()).isEqualTo("write failed");
    }

    @Test
    void rejectsMalformedCommandResultFields() throws Exception {
        for (String payload : List.of(
                "85030041800160",
                "85010040810160",
                "85010141800960",
                "8501014180016664657461696c")) {
            SessionEventRecord record = CODEC.decode(Hex.parse("830102" + payload));
            assertThatExceptionOfType(AgentProtocolException.class)
                    .isThrownBy(() -> CODEC.decodeKnownPayload(record));
        }
    }

    @Test
    void preservesUnknownPayloadAndFutureRecordTailExactly() throws Exception {
        byte[] encoded = Hex.parse("8405197ffe44deadbeef66667574757265");

        SessionEventRecord record = CODEC.decode(encoded);

        assertThat(record.eventId()).isEqualTo(new EventId(5));
        assertThat(record.eventType()).isEqualTo(0x7ffe);
        assertThat(record.encodedPayload().toByteArray()).containsExactly(Hex.parse("44deadbeef"));
        assertThat(record.encodedRecord().toByteArray()).containsExactly(encoded);
        assertThat(record.trailingFieldCount()).isOne();
        assertThat(CODEC.decodeKnownPayload(record)).isEmpty();
        assertThat(CODEC.encodeOpaque(
                record.eventId(),
                record.eventType(),
                record.encodedPayload(),
                List.of(ProtocolBytes.copyOf(Hex.parse("66667574757265")))))
                .containsExactly(encoded);
    }

    @Test
    void decodesUnknownPayloadAndFutureTailFromBoundedRange() throws Exception {
        byte[] encoded = Hex.parse("8405197ffe44deadbeef66667574757265");
        byte[] surrounded = new byte[encoded.length + 4];
        java.util.Arrays.fill(surrounded, (byte) 0xff);
        System.arraycopy(encoded, 0, surrounded, 2, encoded.length);

        SessionEventRecord record = CODEC.decode(surrounded, 2, 2 + encoded.length);

        assertThat(record.encodedPayload().toByteArray()).containsExactly(Hex.parse("44deadbeef"));
        assertThat(record.encodedRecord().toByteArray()).containsExactly(encoded);
        assertThat(record.trailingFieldCount()).isOne();
    }

    @Test
    void ignoresFutureFieldsInsideKnownPayloadAndPreservesOuterTail() throws Exception {
        byte[] encoded = Hex.parse("840619010283185018186a7061796c6f61642d7631697265636f72642d7631");

        SessionEventRecord record = CODEC.decode(encoded);

        assertThat(CODEC.decodeKnownPayload(record))
                .contains(new SessionEventPayload.PtyResize(80, 24));
        assertThat(record.trailingFieldCount()).isOne();
        assertThat(record.encodedRecord().toByteArray()).containsExactly(encoded);
    }

    @Test
    void supportsMaximumUnsignedEventId() throws Exception {
        EventId maximum = EventId.fromUnsigned(new BigInteger("18446744073709551615"));
        SessionEventPayload payload = new SessionEventPayload.ProcessExited(0);

        SessionEventRecord decoded = CODEC.decode(CODEC.encode(maximum, payload));

        assertThat(decoded.eventId()).isEqualTo(maximum);
        assertThat(CODEC.decodeKnownPayload(decoded)).contains(payload);
    }

    @Test
    void incrementallyDecodesJournalSequenceAcrossArbitraryChunks() throws Exception {
        List<byte[]> encoded = List.of(
                CODEC.encode(new EventId(1), new SessionEventPayload.PtyOutput(
                        ProtocolBytes.copyOf(new byte[]{1, 2, 3}))),
                CODEC.encode(new EventId(2), new SessionEventPayload.PtyResize(120, 40)),
                Hex.parse("8403197ffe4200ff00"));
        byte[] sequence = concatenate(encoded);
        SessionEventDecoder decoder = new SessionEventDecoder(LIMITS);
        List<SessionEventRecord> events = new ArrayList<>();

        int position = 0;
        int[] chunkSizes = {1, 7, 2, 11, 3};
        int chunkIndex = 0;
        while (position < sequence.length) {
            int size = Math.min(chunkSizes[chunkIndex++ % chunkSizes.length], sequence.length - position);
            addDecoded(events, decoder.accept(ByteBuffer.wrap(sequence, position, size)));
            position += size;
        }

        assertThat(events).extracting(SessionEventRecord::eventId)
                .containsExactly(new EventId(1), new EventId(2), new EventId(3));
        assertThat(events.get(2).eventType()).isEqualTo(0x7ffe);
        assertThat(events.get(2).trailingFieldCount()).isOne();
        assertThat(decoder.pendingBytes()).isZero();
    }

    @Test
    void incrementallyDecodesTheMaximumJournalPayload() throws Exception {
        AgentProtocolLimits limits = AgentProtocolLimits.journalDefaults();
        byte[] payload = new byte[AgentProtocolLimits.DEFAULT_MAX_MESSAGE_BYTES];
        SessionEventCodec codec = new SessionEventCodec(limits);
        byte[] encoded = codec.encode(
                new EventId(1),
                new SessionEventPayload.PtyOutput(ProtocolBytes.copyOf(payload)));
        SessionEventDecoder decoder = new SessionEventDecoder(limits);
        int firstChunkSize = encoded.length / 2;

        assertThat(encoded.length).isGreaterThan(AgentProtocolLimits.DEFAULT_MAX_MESSAGE_BYTES);
        assertThat(decoder.accept(ByteBuffer.wrap(encoded, 0, firstChunkSize)).outcomes()).isEmpty();
        SequenceDecodeResult<SessionEventRecord> result = decoder.accept(
                ByteBuffer.wrap(encoded, firstChunkSize, encoded.length - firstChunkSize));

        assertThat(result.outcomes())
                .singleElement()
                .isInstanceOf(SequenceDecodeResult.Decoded.class);
        assertThat(result.terminalIssue()).isEmpty();
        assertThat(decoder.pendingBytes()).isZero();
        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> codec.encode(
                        new EventId(2),
                        new SessionEventPayload.PtyOutput(ProtocolBytes.copyOf(
                                new byte[AgentProtocolLimits.DEFAULT_MAX_MESSAGE_BYTES + 1]))))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
    }

    @Test
    void acceptsMaximumSessionHostStartFailureDiagnosticFromJournal() throws Exception {
        byte[] encoded = encodeSessionStartFailed(SESSION_HOST_MAX_START_DIAGNOSTIC_BYTES);

        SessionEventRecord record = new SessionEventCodec(
                AgentProtocolLimits.journalDefaults()).decode(encoded);

        assertThat(record.eventType()).isEqualTo(0x0203);
        assertThat(record.encodedRecord().toByteArray()).containsExactly(encoded);
    }

    @Test
    void encodesStartFailureUsingTheNativeJournalRecordShape() throws Exception {
        SessionEventCodec codec = new SessionEventCodec(AgentProtocolLimits.journalDefaults());

        byte[] encoded = codec.encode(new EventId(1), new SessionEventPayload.SessionStartFailed(
                new CommandId("00000000-0000-0000-0000-000000000001"), "xxx", 0));

        assertThat(encoded).containsExactly(encodeSessionStartFailed(3));
    }

    @Test
    void encodesUnsignedStartFailureOmittedCount() throws Exception {
        SessionEventPayload.SessionStartFailed payload = new SessionEventPayload.SessionStartFailed(
                new CommandId("start-1"), "x", -1L);
        byte[] encoded = CODEC.encode(new EventId(1), payload);

        assertThat(encoded).containsExactly(Hex.parse("8301190203836773746172742d3161781bffffffffffffffff"));
        assertThat(CODEC.decodeKnownPayload(CODEC.decode(encoded))).contains(payload);
    }

    @Test
    void rejectsStartFailureDiagnosticAboveSessionHostMaximum() throws Exception {
        byte[] encoded = encodeSessionStartFailed(SESSION_HOST_MAX_START_DIAGNOSTIC_BYTES + 1);

        assertLimitExceeded(() -> new SessionEventCodec(
                AgentProtocolLimits.journalDefaults()).decode(encoded));
    }

    @Test
    void structurallyRejectsJournalPayloadAboveTheBinaryLimit() {
        int payloadBytes = AgentProtocolLimits.DEFAULT_MAX_MESSAGE_BYTES + 1;
        ByteBuffer encoded = ByteBuffer.allocate(payloadBytes + 10);
        encoded.put((byte) 0x83);
        encoded.put((byte) 0x01);
        encoded.put((byte) 0x19).putShort((short) SessionEventType.PTY_OUTPUT);
        encoded.put((byte) 0x5a).putInt(payloadBytes);

        assertThat(encoded.array().length)
                .isLessThan(AgentProtocolLimits.HARD_MAX_JOURNAL_RECORD_BYTES);
        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> new SessionEventCodec(
                        AgentProtocolLimits.journalDefaults()).decode(encoded.array()))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
    }

    @Test
    void structurallyEnforcesStringLimitsInsideOpaquePayloads() {
        AgentProtocolLimits limits = new AgentProtocolLimits(64, 8, 4, 4, 8);
        SessionEventCodec codec = new SessionEventCodec(limits);

        for (byte[] encoded : List.of(
                Hex.parse("8301197ffe450102030405"),
                Hex.parse("8301197ffe656162636465"))) {
            assertThatExceptionOfType(AgentProtocolException.class)
                    .isThrownBy(() -> codec.decode(encoded))
                    .extracting(AgentProtocolException::reason)
                    .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
        }
    }

    @Test
    void encodeOpaquePreservesRawValuesAtStringLimits() throws Exception {
        SessionEventCodec codec = new SessionEventCodec(smallStringLimits());

        for (byte[] raw : rawValuesAtStringLimits()) {
            byte[] encoded = codec.encodeOpaque(
                    new EventId(1),
                    0x7ffe,
                    ProtocolBytes.copyOf(raw),
                    List.of(ProtocolBytes.copyOf(raw)));
            byte[] expected = concatenate(List.of(Hex.parse("8401197ffe"), raw, raw));
            SessionEventRecord decoded = codec.decode(encoded);

            assertThat(encoded).containsExactly(expected);
            assertThat(decoded.encodedPayload().toByteArray()).containsExactly(raw);
            assertThat(decoded.trailingFieldCount()).isOne();
        }
    }

    @Test
    void encodeOpaqueRejectsPayloadValuesAboveStringLimits() {
        SessionEventCodec codec = new SessionEventCodec(smallStringLimits());

        for (byte[] raw : rawValuesAboveStringLimits()) {
            byte[] encoded = concatenate(List.of(Hex.parse("8301197ffe"), raw));
            assertLimitExceeded(() -> codec.decode(encoded));
            assertLimitExceeded(() -> codec.encodeOpaque(
                    new EventId(1),
                    0x7ffe,
                    ProtocolBytes.copyOf(raw),
                    List.of()));
        }
    }

    @Test
    void encodeOpaqueRejectsTrailingValuesAboveStringLimits() {
        SessionEventCodec codec = new SessionEventCodec(smallStringLimits());

        for (byte[] raw : rawValuesAboveStringLimits()) {
            byte[] encoded = concatenate(List.of(Hex.parse("8401197ffef6"), raw));
            assertLimitExceeded(() -> codec.decode(encoded));
            assertLimitExceeded(() -> codec.encodeOpaque(
                    new EventId(1),
                    0x7ffe,
                    ProtocolBytes.copyOf(Hex.parse("f6")),
                    List.of(ProtocolBytes.copyOf(raw))));
        }
    }

    @Test
    void encodeOpaqueEnforcesCompleteRecordNestingForPayload() throws Exception {
        SessionEventCodec codec = new SessionEventCodec(nestingLimits());
        byte[] atLimit = Hex.parse("8100");
        byte[] aboveLimit = Hex.parse("818100");

        byte[] encoded = codec.encodeOpaque(
                new EventId(1),
                0x7ffe,
                ProtocolBytes.copyOf(atLimit),
                List.of());

        assertThat(codec.decode(encoded).encodedPayload().toByteArray()).containsExactly(atLimit);
        assertLimitExceeded(() -> codec.encodeOpaque(
                new EventId(1),
                0x7ffe,
                ProtocolBytes.copyOf(aboveLimit),
                List.of()));
    }

    @Test
    void encodeOpaqueEnforcesCompleteRecordNestingForTrailingFields() throws Exception {
        SessionEventCodec codec = new SessionEventCodec(nestingLimits());
        byte[] atLimit = Hex.parse("8100");
        byte[] aboveLimit = Hex.parse("818100");

        byte[] encoded = codec.encodeOpaque(
                new EventId(1),
                0x7ffe,
                ProtocolBytes.copyOf(Hex.parse("f6")),
                List.of(ProtocolBytes.copyOf(atLimit)));

        assertThat(codec.decode(encoded).trailingFieldCount()).isOne();
        assertLimitExceeded(() -> codec.encodeOpaque(
                new EventId(1),
                0x7ffe,
                ProtocolBytes.copyOf(Hex.parse("f6")),
                List.of(ProtocolBytes.copyOf(aboveLimit))));
    }

    @Test
    void retainsIncompleteTailAndRejectsInvalidCompleteItems() throws Exception {
        byte[] event = CODEC.encode(
                new EventId(1),
                new SessionEventPayload.PtyOutput(ProtocolBytes.copyOf(new byte[]{1, 2, 3})));
        SessionEventDecoder decoder = new SessionEventDecoder(LIMITS);

        assertThat(decoder.accept(ByteBuffer.wrap(java.util.Arrays.copyOf(event, event.length - 1))).outcomes())
                .isEmpty();
        assertThat(decoder.pendingBytes()).isEqualTo(event.length - 1);
        assertThat(decoder.accept(ByteBuffer.wrap(new byte[]{event[event.length - 1]})).outcomes()).hasSize(1);

        assertThat(decoder.accept(ByteBuffer.wrap(new byte[]{(byte) 0xff})).terminalIssue())
                .get()
                .extracting(issue -> issue.exception().reason())
                .isEqualTo(AgentProtocolException.Reason.MALFORMED_CBOR);
    }

    @Test
    void validatesKnownPayloadShapeAndEventBounds() throws Exception {
        SessionEventRecord invalidResize = CODEC.decode(Hex.parse("83011901028100"));

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decodeKnownPayload(invalidResize))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.INVALID_FIELD);
        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decode(Hex.parse("83011a0001000000")))
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.INVALID_FIELD);
    }

    @Test
    void reportsInvalidTypedPtyValuesWithoutRejectingOpaqueRecords() throws Exception {
        for (String hex : List.of(
                "8301190101826040",     // Empty input identity.
                "830119010182612040",   // Unsafe input identity.
                "830119010282001818",   // Zero columns.
                "830119010282185000")) { // Zero rows.
            byte[] encoded = Hex.parse(hex);
            SessionEventRecord record = CODEC.decode(encoded);
            assertThat(record.encodedRecord().toByteArray()).containsExactly(encoded);
            assertThatExceptionOfType(AgentProtocolException.class)
                    .isThrownBy(() -> CODEC.decodeKnownPayload(record))
                    .withCauseInstanceOf(IllegalArgumentException.class)
                    .extracting(AgentProtocolException::reason)
                    .isEqualTo(AgentProtocolException.Reason.INVALID_FIELD);
        }
    }

    @Test
    void labelsInvalidPtyInputIdentity() throws Exception {
        SessionEventRecord invalidInput = CODEC.decode(Hex.parse("8301190101820140"));

        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(() -> CODEC.decodeKnownPayload(invalidInput))
                .withMessage("PTY_INPUT ptyInputId must be a CBOR text string");
    }

    @Test
    void freezesEventTypeAllocation() {
        assertThat(SessionEventType.HOST_WARNING).isEqualTo(0x0003);
        assertThat(SessionEventType.COMMAND_RESULT).isEqualTo(0x0002);
        assertThat(SessionEventType.PTY_OUTPUT).isEqualTo(0x0100);
        assertThat(SessionEventType.PTY_INPUT).isEqualTo(0x0101);
        assertThat(SessionEventType.PTY_RESIZE).isEqualTo(0x0102);
        assertThat(SessionEventType.PROCESS_EXITED).isEqualTo(0x0201);
    }

    @Test
    void rejectsInvalidHostWarningsWhenEncoding() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new SessionEventPayload.HostWarning(0, "permission denied"));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new SessionEventPayload.HostWarning(65_536, "permission denied"));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new SessionEventPayload.HostWarning(1, ""));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new SessionEventPayload.HostWarning(1, "x".repeat(4097)));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new SessionEventPayload.HostWarning(1, "\ud800"));
    }

    @Test
    void rejectsInvalidHostWarningsWhenDecoding() throws Exception {
        for (ProtocolBytes encodedPayload : List.of(
                hostWarningPayload(65_536, "permission denied"),
                hostWarningPayload(1, ""),
                hostWarningPayload(1, "x".repeat(4097)))) {
            SessionEventRecord record = CODEC.decode(CODEC.encodeOpaque(
                    new EventId(1),
                    SessionEventType.HOST_WARNING,
                    encodedPayload,
                    List.of()));

            assertThatExceptionOfType(AgentProtocolException.class)
                    .isThrownBy(() -> CODEC.decodeKnownPayload(record))
                    .extracting(AgentProtocolException::reason)
                    .isEqualTo(AgentProtocolException.Reason.INVALID_FIELD);
        }
    }

    private static ProtocolBytes hostWarningPayload(int code, String message) throws Exception {
        CborWriter writer = new CborWriter(LIMITS);
        writer.array(2);
        writer.unsigned(code);
        writer.text(message);
        return ProtocolBytes.copyOf(writer.toByteArray());
    }

    private static byte[] concatenate(List<byte[]> items) {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        for (byte[] item : items) {
            output.writeBytes(item);
        }
        return output.toByteArray();
    }

    private static AgentProtocolLimits smallStringLimits() {
        return new AgentProtocolLimits(64, 8, 4, 4, 8);
    }

    private static AgentProtocolLimits nestingLimits() {
        return new AgentProtocolLimits(64, 8, 4, 4, 2);
    }

    private static byte[] encodeSessionStartFailed(int diagnosticBytes) throws Exception {
        AgentProtocolLimits producerLimits = new AgentProtocolLimits(
                AgentProtocolLimits.HARD_MAX_JOURNAL_RECORD_BYTES,
                1_024,
                Math.max(diagnosticBytes, 36),
                AgentProtocolLimits.DEFAULT_MAX_MESSAGE_BYTES,
                64);
        CborWriter writer = new CborWriter(producerLimits);
        writer.array(3);
        writer.unsigned(new EventId(1));
        writer.unsigned(0x0203);
        writer.array(3);
        writer.text("00000000-0000-0000-0000-000000000001");
        writer.text("x".repeat(diagnosticBytes));
        writer.unsigned(0);
        return writer.toByteArray();
    }

    private static List<byte[]> rawValuesAtStringLimits() {
        return List.of(
                Hex.parse("814401020304"),
                Hex.parse("816461626364"),
                Hex.parse("5f420102420304ff"),
                Hex.parse("7f626162626364ff"));
    }

    private static List<byte[]> rawValuesAboveStringLimits() {
        return List.of(
                Hex.parse("81450102030405"),
                Hex.parse("81656162636465"),
                Hex.parse("5f42010243030405ff"),
                Hex.parse("7f62616263636465ff"));
    }

    private static void assertLimitExceeded(org.assertj.core.api.ThrowableAssert.ThrowingCallable callable) {
        assertThatExceptionOfType(AgentProtocolException.class)
                .isThrownBy(callable)
                .extracting(AgentProtocolException::reason)
                .isEqualTo(AgentProtocolException.Reason.LIMIT_EXCEEDED);
    }

    private static com.sun.management.ThreadMXBean allocationBean() {
        assertThat(ManagementFactory.getThreadMXBean())
                .isInstanceOf(com.sun.management.ThreadMXBean.class);
        com.sun.management.ThreadMXBean allocationBean =
                (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertThat(allocationBean.isThreadAllocatedMemorySupported()).isTrue();
        if (!allocationBean.isThreadAllocatedMemoryEnabled()) {
            allocationBean.setThreadAllocatedMemoryEnabled(true);
        }
        return allocationBean;
    }

    private static void addDecoded(
            List<SessionEventRecord> events,
            SequenceDecodeResult<SessionEventRecord> result
    ) {
        for (SequenceDecodeResult.Outcome<SessionEventRecord> outcome : result.outcomes()) {
            if (outcome instanceof SequenceDecodeResult.Decoded<SessionEventRecord> decoded) {
                events.add(decoded.value());
            }
        }
    }
}
