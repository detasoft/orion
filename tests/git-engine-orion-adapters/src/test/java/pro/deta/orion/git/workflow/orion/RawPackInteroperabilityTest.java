package pro.deta.orion.git.workflow.orion;

import pro.deta.orion.transport.client.Credentials;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.git.nativestorage.GitStorage;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.client.GitClientExchanges;
import pro.deta.orion.git.client.GitTransportScheme;
import pro.deta.orion.git.client.GitClientRepository;
import pro.deta.orion.git.client.GitUploadPackRequest;
import pro.deta.orion.git.client.GitUploadPackResult;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.index.PackMetadata;
import pro.deta.orion.git.parser.v2.GitPackWriter;
import pro.deta.orion.git.workflow.GitClients;
import pro.deta.orion.git.workflow.GitRemoteRepository;
import pro.deta.orion.git.workflow.GitServer;
import pro.deta.orion.git.workflow.GitServers;
import pro.deta.orion.git.workflow.GitWorkTree;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static pro.deta.orion.git.client.GitTransportScheme.*;

class RawPackInteroperabilityTest {
    @org.junit.jupiter.api.extension.RegisterExtension
    final pro.deta.orion.test.util.OrionTestRuntime testRuntime =
            new pro.deta.orion.test.util.OrionTestRuntime();

    @TempDir
    Path directory;

    static Stream<Arguments> matrix() {
        return Stream.of(Arguments.of("orion", GIT), Arguments.of("orion", HTTP),
                Arguments.of("orion", SSH), Arguments.of("git", GIT), Arguments.of("jgit", GIT));
    }

    @ParameterizedTest(name = "Orion raw fetch from {0} over {1}")
    @MethodSource("matrix")
    void incrementallyFetchesRawPackAfterDetailedAcknowledgments(String engine, GitTransportScheme scheme)
            throws Exception {
        GitServer selected = switch (engine) {
            case "orion" -> new OrionGitServer(scheme);
            case "git" -> GitServers.git();
            case "jgit" -> GitServers.jgit();
            default -> throw new IllegalArgumentException(engine);
        };
        try (GitServer server = selected;
             Credentials credentials = scheme == SSH ? OrionGitServer.sshCredentials() : Credentials.none();
             GitWorkTree source = GitClients.jgitAllowAllSsh().init(directory.resolve("source"))) {
            source.writeFile("README.md", "initial\n");
            source.add("README.md");
            source.commit("initial");
            String common = source.head();
            GitRemoteRepository remote = server.createRemoteRepository(directory.resolve("server"), "project.git");
            GitClientRepository client = GitClientRepository.open(URI.create(remote.uri()), credentials);
            source.addRemote("origin", remote);
            source.push("origin", "main");
            try (GitStorage storage = GitStorage.file(directory.resolve("copy"), testRuntime.events());
                 NativeGitRepository copy = storage.create(RepositoryName.parse("project"))
                         .valueOrFailure("repository")) {
                fetch(client, common, List.of(), copy);
                source.writeFile("README.md", "updated\n");
                source.add("README.md");
                source.commit("second");
                source.push("origin", "main");
                fetch(client, source.head(), List.of(common), copy);
                copy.updateRef(RefUpdate.fromWire("refs/heads/main", "0".repeat(40), source.head()));
                assertThat(new String(copy.ref("main").read(file -> file.entry("README.md").readBytes()),
                        StandardCharsets.UTF_8)).isEqualTo("updated\n");
            }
        }
    }

    private static void fetch(GitClientRepository client, String want,
            List<String> haves, NativeGitRepository copy) throws Exception {
        try (GitPackWriter pack = copy.newPack()) {
            GitUploadPackRequest<PackMetadata> request = new GitUploadPackRequest<>(
                    List.of(want), haves, pack::ingest, ignored -> { });
            GitUploadPackResult<PackMetadata> result =
                    OrionGitClient.requireSuccess(GitClientExchanges.fetchRaw(client, request), "raw fetch");
            assertThat(result.advertisement().capabilities()).contains("multi_ack_detailed")
                    .doesNotContain("side-band", "side-band-64k");
            assertThat(result.packBytes()).isPositive();
            pack.publish();
        }
    }
}
