package pro.deta.orion.git.parser.v2.read;

import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.id.ObjectId;
import pro.deta.orion.net.io.BufferedByteInputV2;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Optional;

public final class HashedGitObjectRead extends CompressedGitObjectRead<ObjectId> {
    @Override
    protected ObjectId readDecompressed(GitObjectType type, long size, Optional<ObjectId> baseId,
            BufferedByteInputV2 content)
            throws IOException {
        MessageDigest digest = GitHashAlgorithm.SHA1.objectHash(type, size);
        ByteBuffer buffer;
        while ((buffer = content.buffer()) != null) {
            digest.update(buffer);
        }
        return new ObjectId(digest.digest());
    }
}
