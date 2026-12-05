package pro.deta.orion.acl;

import java.nio.file.Path;

public record RootPasswordReset(boolean enabled, Path destination) {
    public RootPasswordReset(boolean enabled) {
        this(enabled, null);
    }
}
