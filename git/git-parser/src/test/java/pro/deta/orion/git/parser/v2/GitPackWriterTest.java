package pro.deta.orion.git.parser.v2;

import org.junit.jupiter.api.Test;
import pro.deta.orion.git.parser.v2.data.GitObjectType;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.git.parser.v2.index.memory.InMemoryIndex;
import pro.deta.orion.git.parser.v2.storage.memory.InMemoryStorage;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class GitPackWriterTest {
    @Test
    void writesARepeatedObjectOnce() throws Exception {
        byte[] content = "same".getBytes(StandardCharsets.UTF_8);
        try (GitPackWriter writer = new GitPackWriter(new InMemoryStorage(), new InMemoryIndex(new RefId("refs/heads/main")))) {
            assertThat(writer.add(GitObjectType.BLOB, content)).isEqualTo(writer.add(GitObjectType.BLOB, content));
            assertThat(writer.publish().objectCount()).isEqualTo(1);
        }
    }
}
