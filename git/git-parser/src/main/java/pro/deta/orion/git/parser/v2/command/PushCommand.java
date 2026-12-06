package pro.deta.orion.git.parser.v2.command;

import pro.deta.orion.git.parser.v2.GitRepositoryContext;
import pro.deta.orion.git.parser.v2.capability.GitCapabilities;
import pro.deta.orion.git.parser.v2.capability.GitCapability;
import pro.deta.orion.git.parser.v2.data.GitProtocolVersion;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;
import pro.deta.orion.git.parser.v2.id.PackChecksum;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.pack.PackIngestor;
import pro.deta.orion.git.parser.v2.proto.GitProtocolContext;
import pro.deta.orion.git.parser.v2.push.PushRequest;
import pro.deta.orion.git.parser.v2.storage.GitStorageAccess;
import pro.deta.orion.net.io.BufferedByteInputV2;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

public final class PushCommand implements GitCommand {
    private final GitStorageAccess storage;
    private final GitRepositoryContext repository;
    private final GitCapabilities advertisedCapabilities;

    public PushCommand(GitRepositoryContext repository, GitCapabilities advertisedCapabilities) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.storage = repository.storage();
        this.advertisedCapabilities = new GitCapabilities(advertisedCapabilities);
    }

    @Override
    public void action(GitProtocolContext protocolContext) throws IOException {
        if (protocolContext.version() == GitProtocolVersion.V2) {
            throw new IOException("receive-pack requires the legacy push protocol");
        }
        PushRequest request = PushRequest.parse(protocolContext.reader(), advertisedCapabilities);
        if (request.updates().isEmpty()) {
            return;
        }
        boolean unpacked = true;
        List<RefUpdateResult> results;
        Optional<PackChecksum> received = Optional.empty();
        try {
            if (request.requiresPack()) {
                received = Optional.of(receivePack(protocolContext.input()));
            }
        } catch (IOException failure) {
            if (!request.capabilities().has(GitCapability.REPORT_STATUS)
                    && !request.capabilities().has(GitCapability.REPORT_STATUS_V2)) {
                throw failure;
            }
            unpacked = false;
        }
        if (!unpacked) {
            results = new ArrayList<>(request.updates().size());
            for (RefUpdate update : request.updates()) {
                results.add(new RefUpdateResult(update, RefUpdateResult.Status.STORAGE_ERROR, Optional.empty()));
            }
        } else {
            results = repository.publish(received, request.updates(),
                    request.capabilities().has(GitCapability.ATOMIC));
        }
        protocolContext.writer().writePushStatus(request.capabilities(), unpacked, results);
    }

    private PackChecksum receivePack(BufferedByteInputV2 input) throws IOException {
        return repository.withPackAccess(access -> {
            PackMetadata pack;
            try (PackIngestor ingestor = new PackIngestor(input, storage, access)) {
                pack = ingestor.ingest();
            }
            if (!storage.exists(pack.packId())) {
                throw new IOException("Cannot publish missing pack: " + pack.packId());
            }
            storage.apply();
            return access.publishIndex(pack).packChecksum();
        });
    }
}
