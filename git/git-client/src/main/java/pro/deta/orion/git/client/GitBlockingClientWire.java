package pro.deta.orion.git.client;

import pro.deta.orion.git.parser.wire.exchange.InitialRequestService;
import io.netty.buffer.ByteBuf;
import pro.deta.orion.git.parser.v2.pkt.GitPktLine;
import pro.deta.orion.git.parser.wire.GitBlockingWireTransport;
import pro.deta.orion.git.parser.wire.GitPktLineFormatException;
import pro.deta.orion.net.io.BufferedByteInputV2;
import pro.deta.orion.net.io.BufferedByteOutput;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class GitBlockingClientWire {
    private static final int MAXIMUM_REPORT_STATUS_BYTES = 1024 * 1024;

    private final GitBlockingWireTransport wire;
    private final BufferedByteInputV2 input;

    private final GitClientTransportSession session;
    private final long packLimit;
    private GitClientFailure.Phase phase = GitClientFailure.Phase.ADVERTISEMENT;

    GitBlockingClientWire(GitClientTransportSession session, long packLimit) {
        this.session = session;
        this.packLimit = packLimit;
        input = session.input();
        wire = new GitBlockingWireTransport(input, session.output());
    }

    GitRemoteAdvertisement readAdvertisement(InitialRequestService service)
            throws IOException {
        List<String> lines = new ArrayList<>();
        while (true) {
            GitPktLine packet = readPacket(
                    GitClientFailure.Phase.ADVERTISEMENT);
            if (packet == GitPktLine.Control.FLUSH) {
                break;
            }
            byte[] payload = requireData(packet, GitClientFailure.Phase.ADVERTISEMENT).content();
            String line = text(payload, GitClientFailure.Phase.ADVERTISEMENT, StandardCharsets.UTF_8);
            if (lines.isEmpty() && "version 1".equals(stripLf(line))) {
                continue;
            }
            rejectServerError(line, GitClientFailure.Phase.ADVERTISEMENT);
            lines.add(stripLf(line));
        }
        return parseAdvertisement(lines, service);
    }

    GitClientFailure.Phase phase() {
        return phase;
    }

    <T> GitUploadPackResult<T> fetch(GitRemoteAdvertisement advertised, GitUploadPackRequest<T> request)
            throws IOException {
        phase = GitClientFailure.Phase.NEGOTIATION;
        writeUploadRequest(request, advertised);
        session.finishRequest();
        phase = GitClientFailure.Phase.PACK_TRANSFER;
        return readUploadPack(request, advertised, packLimit);
    }

    GitReceivePackResult push(GitRemoteAdvertisement advertised, GitReceivePackRequest request)
            throws IOException {
        phase = GitClientFailure.Phase.PACK_TRANSFER;
        writeReceiveRequest(request, advertised, session.output(), packLimit);
        session.finishRequest();
        phase = GitClientFailure.Phase.REPORT_STATUS;
        return readReceiveStatus(advertised, request);
    }

    private void writeUploadRequest(
            GitUploadPackRequest<?> request,
            GitRemoteAdvertisement advertisement)
            throws IOException {
        Set<String> capabilities = advertisement.capabilities();
        List<String> selected = new ArrayList<>();
        if (capabilities.contains("side-band-64k")) {
            selected.add("side-band-64k");
        } else if (capabilities.contains("side-band")) {
            selected.add("side-band");
        }
        if (capabilities.contains("multi_ack_detailed")) {
            selected.add("multi_ack_detailed");
        }
        for (int index = 0; index < request.wants().size(); index++) {
            String suffix = index == 0 && !selected.isEmpty()
                    ? " " + String.join(" ", selected)
                    : "";
            wire.writeTextLine("want " + request.wants().get(index) + suffix);
        }
        wire.writeFlush();
        for (String have : request.haves()) {
            wire.writeTextLine("have " + have);
        }
        wire.writeTextLine("done");
    }

    private <T> GitUploadPackResult<T> readUploadPack(
            GitUploadPackRequest<T> request,
            GitRemoteAdvertisement advertisement,
            long maximumPackBytes)
            throws IOException {
        boolean sideBand = advertisement.capabilities().contains("side-band-64k")
                || advertisement.capabilities().contains("side-band");
        while (true) {
            GitPktLine packet = readPacket(
                    GitClientFailure.Phase.NEGOTIATION);
            if (!(packet instanceof GitPktLine.Data data)) {
                throw protocolFailure(
                        GitClientFailure.Kind.MALFORMED_RESPONSE,
                        GitClientFailure.Phase.NEGOTIATION,
                        "Expected upload-pack negotiation response");
            }
            if (sideBand && isSideBand(data.content())) {
                return readPack(packet, request, advertisement, maximumPackBytes);
            }
            String line = stripLf(text(
                    data.content(), GitClientFailure.Phase.NEGOTIATION, StandardCharsets.US_ASCII));
            rejectServerError(line, GitClientFailure.Phase.NEGOTIATION);
            if (!"NAK".equals(line) && !line.startsWith("ACK ")) {
                throw protocolFailure(
                        GitClientFailure.Kind.MALFORMED_RESPONSE,
                        GitClientFailure.Phase.NEGOTIATION,
                        "Unexpected upload-pack negotiation response");
            }
            if (line.startsWith("ACK ") && (line.endsWith(" common")
                    || line.endsWith(" ready") || line.endsWith(" continue"))) {
                continue;
            }
            if (!sideBand) {
                return readPack(null, request, advertisement, maximumPackBytes);
            }
        }
    }

    private <T> GitUploadPackResult<T> readPack(
            GitPktLine first,
            GitUploadPackRequest<T> request,
            GitRemoteAdvertisement advertisement,
            long maximumPackBytes)
            throws IOException {
        PackInput source = new PackInput(first, request, maximumPackBytes);
        try (BufferedByteInputV2 pack = new BufferedByteInputV2(source)) {
            T value;
            try {
                value = request.packReader().read(pack);
            } catch (IOException local) {
                if (source.failure != null) throw source.failure;
                throw new UncheckedIOException(local);
            }
            if (source.failure != null) {
                throw source.failure;
            }
            if (pack.buffer() != null) {
                throw protocolFailure(GitClientFailure.Kind.MALFORMED_RESPONSE,
                        GitClientFailure.Phase.PACK_TRANSFER, "Unexpected unread bytes after pack reader");
            }
            return new GitUploadPackResult<>(advertisement, source.total, value);
        }
    }

    private void writeReceiveRequest(
            GitReceivePackRequest request,
            GitRemoteAdvertisement advertisement,
            BufferedByteOutput output,
            long maximumPackBytes)
            throws IOException {
        requireCapability(
                advertisement, "report-status", GitClientFailure.Phase.NEGOTIATION);
        List<String> selected = new ArrayList<>();
        selected.add("report-status");
        if (request.atomic()) {
            requireCapability(
                    advertisement,
                    "atomic",
                    GitClientFailure.Phase.NEGOTIATION);
            selected.add("atomic");
        }
        boolean deletesRef = false;
        boolean sendsPack = false;
        for (GitReceivePackRequest.Command command : request.commands()) {
            if (GitClientValidation.NULL_ID.equalsIgnoreCase(
                    command.newObjectId())) {
                deletesRef = true;
            } else {
                sendsPack = true;
            }
        }
        if (deletesRef) {
            requireCapability(
                    advertisement,
                    "delete-refs",
                    GitClientFailure.Phase.NEGOTIATION);
            selected.add("delete-refs");
        }
        boolean sideBand = advertisement.capabilities().contains("side-band-64k");
        if (sideBand) {
            selected.add("side-band-64k");
        }
        for (int index = 0; index < request.commands().size(); index++) {
            GitReceivePackRequest.Command command = request.commands().get(index);
            String suffix = index == 0
                    ? "\0" + String.join(" ", selected)
                    : "";
            wire.writeTextLine(command.oldObjectId()
                    + " " + command.newObjectId()
                    + " " + command.refName()
                    + suffix);
        }
        wire.writeFlush();
        if (sendsPack) {
            LimitedPackOutput sink = new LimitedPackOutput(output, maximumPackBytes);
            try {
                request.packSource().writeTo(sink);
            } catch (PackSizeLimitException error) {
                throw protocolFailure(
                        GitClientFailure.Kind.PACK_SIZE_LIMIT_EXCEEDED,
                        GitClientFailure.Phase.PACK_TRANSFER,
                        "Local pack exceeds configured size limit",
                        error);
            } catch (IOException local) {
                if (sink.failure != null) throw sink.failure;
                throw new UncheckedIOException(local);
            }
        }
    }

    private GitReceivePackResult readReceiveStatus(
            GitRemoteAdvertisement advertisement,
            GitReceivePackRequest request)
            throws IOException {
        boolean sideBand = advertisement.capabilities().contains("side-band-64k");
        List<String> lines = sideBand
                ? readSideBandStatus()
                : readDirectStatus();
        if (lines.isEmpty() || !lines.getFirst().startsWith("unpack ")) {
            throw protocolFailure(
                    GitClientFailure.Kind.MALFORMED_RESPONSE,
                    GitClientFailure.Phase.REPORT_STATUS,
                    "Receive-pack response is missing unpack status");
        }
        String unpackStatus = lines.getFirst().substring("unpack ".length());
        if (unpackStatus.isBlank()) {
            throw protocolFailure(
                    GitClientFailure.Kind.MALFORMED_RESPONSE,
                    GitClientFailure.Phase.REPORT_STATUS,
                    "Receive-pack response is missing unpack status");
        }
        List<GitReceivePackResult.RefStatus> refs = new ArrayList<>();
        for (int index = 1; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line.startsWith("ok ")) {
                refs.add(new GitReceivePackResult.RefStatus(
                        line.substring(3), true, ""));
                continue;
            }
            if (line.startsWith("ng ")) {
                int separator = line.indexOf(' ', 3);
                if (separator > 3) {
                    refs.add(new GitReceivePackResult.RefStatus(
                            line.substring(3, separator),
                            false,
                            line.substring(separator + 1)));
                    continue;
                }
            }
            throw protocolFailure(
                    GitClientFailure.Kind.MALFORMED_RESPONSE,
                    GitClientFailure.Phase.REPORT_STATUS,
                    "Malformed receive-pack ref status");
        }
        Map<String, GitReceivePackResult.RefStatus> byName = new LinkedHashMap<>();
        for (GitReceivePackResult.RefStatus ref : refs) {
            if (byName.put(ref.refName(), ref) != null) throw malformedStatus();
        }
        refs.clear();
        for (GitReceivePackRequest.Command command : request.commands()) {
            GitReceivePackResult.RefStatus status = byName.remove(command.refName());
            if (status == null) throw malformedStatus();
            refs.add(status);
        }
        if (!byName.isEmpty()) throw malformedStatus();
        return new GitReceivePackResult(advertisement, unpackStatus, refs);
    }

    private List<String> readDirectStatus()
            throws IOException {
        List<String> lines = new ArrayList<>();
        int statusBytes = 0;
        while (true) {
            GitPktLine packet = readPacket(
                    GitClientFailure.Phase.REPORT_STATUS);
            statusBytes += packet.length();
            requireStatusSize(statusBytes);
            if (packet == GitPktLine.Control.FLUSH) {
                return List.copyOf(lines);
            }
            byte[] payload = requireData(packet, GitClientFailure.Phase.REPORT_STATUS).content();
            lines.add(stripLf(text(payload, GitClientFailure.Phase.REPORT_STATUS, StandardCharsets.UTF_8)));
        }
    }

    private List<String> readSideBandStatus()
            throws IOException {
        ByteArrayOutputStream status = new ByteArrayOutputStream();
        while (true) {
            GitPktLine packet = readPacket(
                    GitClientFailure.Phase.REPORT_STATUS);
            if (packet == GitPktLine.Control.FLUSH) {
                return parsePacketLines(status.toByteArray());
            }
            byte[] payload = requireData(packet, GitClientFailure.Phase.REPORT_STATUS).content();
            if (payload.length == 0) {
                throw protocolFailure(
                        GitClientFailure.Kind.MALFORMED_RESPONSE,
                        GitClientFailure.Phase.REPORT_STATUS,
                        "Side-band status packet is empty");
            }
            int channel = payload[0] & 0xff;
            int dataLength = payload.length - 1;
            if (channel == 1) {
                requireStatusSize(status.size() + dataLength);
                status.write(payload, 1, dataLength);
            } else if (channel == 3) {
                throw protocolFailure(
                        GitClientFailure.Kind.SIDE_BAND_ERROR,
                        GitClientFailure.Phase.REPORT_STATUS,
                        sanitized(new String(payload, 1, dataLength, StandardCharsets.UTF_8)));
            } else if (channel != 2) {
                throw protocolFailure(
                        GitClientFailure.Kind.MALFORMED_RESPONSE,
                        GitClientFailure.Phase.REPORT_STATUS,
                        "Unknown Git side-band channel");
            }
        }
    }

    private static void requireStatusSize(int bytes) throws GitClientException {
        if (bytes > MAXIMUM_REPORT_STATUS_BYTES) {
            throw protocolFailure(
                    GitClientFailure.Kind.MALFORMED_RESPONSE,
                    GitClientFailure.Phase.REPORT_STATUS,
                    "Receive-pack status exceeds size limit");
        }
    }

    private static List<String> parsePacketLines(byte[] bytes)
            throws GitClientException {
        List<String> lines = new ArrayList<>();
        try (BufferedByteInputV2 input = new BufferedByteInputV2(new ByteArrayInputStream(bytes))) {
            while (true) {
                GitPktLine packet = GitPktLine.readNextFrom(input)
                        .orElseThrow(() -> new EOFException("Expected a Git pkt-line"));
                switch (packet) {
                    case GitPktLine.Control.FLUSH -> {
                        if (input.buffer() != null) {
                            throw malformedStatus();
                        }
                        return List.copyOf(lines);
                    }
                    case GitPktLine.Data data -> lines.add(stripLf(text(
                            data.content(), GitClientFailure.Phase.REPORT_STATUS, StandardCharsets.UTF_8)));
                    case GitPktLine.Control.DELIMITER, GitPktLine.Control.RESPONSE_END -> throw malformedStatus();
                }
            }
        } catch (IOException error) {
            throw malformedStatus();
        }
    }

    private static GitRemoteAdvertisement parseAdvertisement(List<String> lines, InitialRequestService service)
            throws GitClientException {
        Set<String> capabilities = new LinkedHashSet<>();
        Map<String, RefBuilder> refs = new LinkedHashMap<>();
        boolean capabilitiesRead = false;
        for (int index = 0; index < lines.size(); index++) {
            String line = lines.get(index);
            if (line.startsWith("shallow ")) {
                validateShallowAdvertisement(line);
                continue;
            }
            if (!capabilitiesRead) {
                capabilitiesRead = true;
                int separator = line.indexOf('\0');
                if (separator >= 0) {
                    String capabilityText = line.substring(separator + 1).trim();
                    line = line.substring(0, separator);
                    if (!capabilityText.isEmpty()) {
                        capabilities.addAll(List.of(capabilityText.split(" ")));
                    }
                }
            }
            int separator = line.indexOf(' ');
            if (separator != 40 || line.length() <= 41) {
                throw malformedAdvertisement();
            }
            String objectId = line.substring(0, separator);
            String name = line.substring(separator + 1);
            try {
                GitClientValidation.requireObjectId(objectId, "objectId");
                if (service == InitialRequestService.RECEIVE_PACK && ".have".equals(name)) {
                    continue;
                }
                if (GitClientValidation.NULL_ID.equals(objectId)
                        && "capabilities^{}".equals(name)) {
                    continue;
                }
                if (name.endsWith("^{}")) {
                    String baseName = name.substring(0, name.length() - 3);
                    RefBuilder base = refs.get(baseName);
                    if (base == null) {
                        throw malformedAdvertisement();
                    }
                    base.peeledObjectId = objectId;
                } else {
                    GitClientValidation.requireAdvertisedRefName(name, "refName");
                    if (refs.putIfAbsent(
                            name, new RefBuilder(objectId, name)) != null) {
                        throw malformedAdvertisement();
                    }
                }
            } catch (IllegalArgumentException error) {
                throw malformedAdvertisement();
            }
        }
        List<GitRemoteAdvertisement.Ref> outputRefs = new ArrayList<>();
        for (RefBuilder ref : refs.values()) {
            outputRefs.add(new GitRemoteAdvertisement.Ref(
                    ref.objectId,
                    ref.name,
                    Optional.ofNullable(ref.peeledObjectId)));
        }
        return new GitRemoteAdvertisement(capabilities, outputRefs);
    }

    private static void validateShallowAdvertisement(String line)
            throws GitClientException {
        try {
            GitClientValidation.requireObjectId(
                    line.substring("shallow ".length()), "objectId");
        } catch (IllegalArgumentException error) {
            throw malformedAdvertisement();
        }
    }

    private GitPktLine readPacket(
            GitClientFailure.Phase phase)
            throws IOException {
        try {
            return wire.readPacket();
        } catch (EOFException error) {
            throw protocolFailure(
                    GitClientFailure.Kind.UNEXPECTED_END_OF_STREAM,
                    phase,
                    "Remote Git session ended unexpectedly",
                    error);
        } catch (InterruptedIOException error) {
            throw protocolFailure(
                    GitClientFailure.Kind.TIMEOUT,
                    phase,
                    true,
                    "Remote Git operation timed out",
                    error);
        } catch (GitPktLineFormatException error) {
            throw protocolFailure(
                    GitClientFailure.Kind.MALFORMED_RESPONSE,
                    phase,
                    "Failed to read Git wire response",
                    error);
        }
    }

    private static GitPktLine.Data requireData(
            GitPktLine packet,
            GitClientFailure.Phase phase) throws GitClientException {
        if (packet instanceof GitPktLine.Data data) {
            return data;
        }
        throw protocolFailure(
                GitClientFailure.Kind.MALFORMED_RESPONSE,
                phase,
                "Unexpected Git wire control packet");
    }

    private static String text(byte[] payload, GitClientFailure.Phase phase, Charset charset)
            throws GitClientException {
        String text;
        try {
            text = charset.newDecoder().decode(ByteBuffer.wrap(payload)).toString();
        } catch (CharacterCodingException error) {
            throw protocolFailure(GitClientFailure.Kind.MALFORMED_RESPONSE, phase,
                    "Git response contains invalid text bytes");
        }
        for (byte current : payload) {
            int value = current & 0xff;
            if (value != 0 && value != '\n'
                    && (value < 0x20 || value == 0x7f)) {
                throw protocolFailure(
                        GitClientFailure.Kind.MALFORMED_RESPONSE,
                        phase,
                        "Git response contains invalid text bytes");
            }
        }
        return text;
    }

    private static void requireCapability(
            GitRemoteAdvertisement advertisement,
            String capability,
            GitClientFailure.Phase phase) throws GitClientException {
        if (!advertisement.capabilities().contains(capability)) {
            throw protocolFailure(
                    GitClientFailure.Kind.CAPABILITY_MISSING,
                    phase,
                    "Remote Git service does not support " + capability);
        }
    }

    private static void rejectServerError(
            String line,
            GitClientFailure.Phase phase) throws GitClientException {
        if (line.startsWith("ERR ")) {
            throw protocolFailure(
                    GitClientFailure.Kind.SERVER_ERROR,
                    phase,
                    sanitized(line.substring(4)));
        }
    }

    private static boolean isSideBand(byte[] payload) {
        if (payload.length == 0) {
            return false;
        }
        int channel = payload[0] & 0xff;
        return channel >= 1 && channel <= 3;
    }

    private static String stripLf(String value) {
        return value.endsWith("\n")
                ? value.substring(0, value.length() - 1)
                : value;
    }

    private static String sanitized(String value) {
        String cleaned = value.replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "?").trim();
        if (cleaned.isBlank()) {
            return "Remote Git service reported an error";
        }
        return cleaned.length() <= 512 ? cleaned : cleaned.substring(0, 512);
    }

    private static GitClientException malformedAdvertisement() {
        return protocolFailure(
                GitClientFailure.Kind.MALFORMED_RESPONSE,
                GitClientFailure.Phase.ADVERTISEMENT,
                "Malformed remote Git advertisement");
    }

    private static GitClientException malformedStatus() {
        return protocolFailure(
                GitClientFailure.Kind.MALFORMED_RESPONSE,
                GitClientFailure.Phase.REPORT_STATUS,
                "Malformed receive-pack report status");
    }

    private static GitClientException protocolFailure(
            GitClientFailure.Kind kind,
            GitClientFailure.Phase phase,
            String message) {
        return protocolFailure(kind, phase, message, null);
    }

    private static GitClientException protocolFailure(
            GitClientFailure.Kind kind,
            GitClientFailure.Phase phase,
            boolean retryable,
            String message,
            Throwable cause) {
        return new GitClientException(new GitClientFailure(
                kind, phase, retryable, message, cause));
    }

    private static GitClientException protocolFailure(
            GitClientFailure.Kind kind,
            GitClientFailure.Phase phase,
            String message,
            Throwable cause) {
        return new GitClientException(new GitClientFailure(
                kind, phase, false, message, cause));
    }

    private static final class RefBuilder {
        private final String objectId;
        private final String name;
        private String peeledObjectId;

        private RefBuilder(String objectId, String name) {
            this.objectId = objectId;
            this.name = name;
        }
    }

    /** Borrows the session input and exposes only pack payload, preserving protocol failure details. */
    private final class PackInput implements BufferedByteInputV2.Source {
        private final GitUploadPackRequest<?> request;
        private final long maximumBytes;
        private final boolean sideBand;
        private GitPktLine first;
        private long total;
        private IOException failure;

        private PackInput(GitPktLine first, GitUploadPackRequest<?> request, long maximumBytes) {
            this.first = first;
            this.request = request;
            this.maximumBytes = maximumBytes;
            sideBand = first != null;
        }

        @Override
        public ByteBuffer read() throws IOException {
            try {
                ByteBuffer bytes = sideBand ? readPayload() : input.buffer();
                if (bytes != null) {
                    if (bytes.remaining() > maximumBytes - total) {
                        throw protocolFailure(GitClientFailure.Kind.PACK_SIZE_LIMIT_EXCEEDED,
                                GitClientFailure.Phase.PACK_TRANSFER, "Remote pack exceeds configured size limit");
                    }
                    total += bytes.remaining();
                }
                return bytes;
            } catch (IOException error) {
                failure = error;
                throw error;
            }
        }

        private ByteBuffer readPayload() throws IOException {
            while (true) {
                GitPktLine packet = first;
                first = null;
                if (packet == null) {
                    packet = readPacket(GitClientFailure.Phase.PACK_TRANSFER);
                }
                if (packet == GitPktLine.Control.FLUSH) {
                    return null;
                }
                byte[] payload = requireData(packet, GitClientFailure.Phase.PACK_TRANSFER).content();
                if (payload.length == 0) {
                    throw protocolFailure(GitClientFailure.Kind.MALFORMED_RESPONSE,
                            GitClientFailure.Phase.PACK_TRANSFER, "Side-band packet is empty");
                }
                int channel = payload[0] & 0xff;
                if (channel == 1) {
                    return ByteBuffer.wrap(payload, 1, payload.length - 1);
                }
                if (channel == 2) {
                    request.progress().accept(new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8));
                } else if (channel == 3) {
                    throw protocolFailure(GitClientFailure.Kind.SIDE_BAND_ERROR,
                            GitClientFailure.Phase.PACK_TRANSFER,
                            sanitized(new String(payload, 1, payload.length - 1, StandardCharsets.UTF_8)));
                } else {
                    throw protocolFailure(GitClientFailure.Kind.MALFORMED_RESPONSE,
                            GitClientFailure.Phase.PACK_TRANSFER, "Unknown Git side-band channel");
                }
            }
        }

        @Override
        public void release() { }

        @Override
        public void close() { }
    }

    private static final class LimitedPackOutput implements BufferedByteOutput {
        private final BufferedByteOutput delegate;
        private final long maximumBytes;
        private long written;
        private IOException failure;

        private LimitedPackOutput(
                BufferedByteOutput delegate,
                long maximumBytes) {
            this.delegate = delegate;
            this.maximumBytes = maximumBytes;
        }

        @Override
        public void write(ByteBuf buffer) throws IOException {
            int length = buffer.readableBytes();
            if (written + length > maximumBytes) {
                throw new PackSizeLimitException();
            }
            try {
                delegate.write(buffer);
            } catch (IOException error) {
                failure = error;
                throw error;
            }
            written += length;
        }

        @Override
        public void flush() throws IOException {
            try {
                delegate.flush();
            } catch (IOException error) {
                failure = error;
                throw error;
            }
        }
    }

    private static final class PackSizeLimitException extends IOException {
    }
}
