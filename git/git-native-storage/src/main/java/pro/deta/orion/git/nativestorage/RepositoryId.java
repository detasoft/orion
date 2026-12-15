package pro.deta.orion.git.nativestorage;

import java.util.Objects;
import java.util.UUID;

/** The lookup name and identity of one open repository, shared by its proxy views. */
public record RepositoryId(String name, UUID instanceId) {
    public RepositoryId {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(instanceId, "instanceId");
    }
}
