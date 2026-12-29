package pro.deta.orion.git.sync;

import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.id.ObjectId.CommitId;
import pro.deta.orion.git.parser.v2.id.RefId;

import java.io.IOException;

public interface GitRemoteGateway extends AutoCloseable {
    CommitId pull(NativeGitRepository repository, RefId source, RefId target) throws IOException;

    GitHeads fetchHeads(NativeGitRepository repository)
            throws GitRemoteException;

    GitHeads listHeads() throws GitRemoteException;

    GitPushOutcome pushHead(
            NativeGitRepository repository,
            String refName,
            String expectedRemoteId,
            String desiredId) throws GitRemoteException;

    @Override
    void close();
}
