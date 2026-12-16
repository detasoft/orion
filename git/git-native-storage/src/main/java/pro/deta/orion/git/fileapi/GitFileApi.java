package pro.deta.orion.git.fileapi;

import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.util.CheckedFunction;
import pro.deta.orion.util.VcResource;
import pro.deta.orion.util.VcRevision;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Optional;

/** Opening a ref pins its current commit for the lifetime of the operation. */
public final class GitFileApi extends VcResource<GitFileAccess> {
    final NativeGitRepository repository;

    public GitFileApi(NativeGitRepository repository) {
        super(repository.events());
        this.repository = repository;
    }

    public GitFileAccess open(VcRevision.Ref ref) throws IOException {
        String hash = repository.index().withAccess(access -> access.findRef(new RefId(ref.value()))
                .orElseThrow(() -> new FileNotFoundException("Ref not found: " + ref.value())).toHex());
        return open(new VcRevision.Stored(hash, Optional.of(ref)));
    }

    public <T, E extends Exception> T read(VcRevision.Ref ref, CheckedFunction<GitFileAccess, T, E> action)
            throws IOException, E {
        try (GitFileAccess files = open(ref)) {
            return action.apply(files);
        }
    }

    @Override
    protected GitFileAccess createOperation(VcRevision.ReadTarget revision) {
        return GitFileApiSupport.open(this, revision);
    }
}
