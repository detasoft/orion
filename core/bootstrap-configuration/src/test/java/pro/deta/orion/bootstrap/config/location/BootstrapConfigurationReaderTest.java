package pro.deta.orion.bootstrap.config.location;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BootstrapConfigurationReaderTest {
    @TempDir
    private Path tempDir;

    @Test
    void readsFirstAvailableDefaultLocation() {
        BootstrapConfigurationReader provider = new BootstrapConfigurationReader(
                new String[]{"classpath://location-provider-default.yml"},
                false);

        BootstrapConfiguration configuration = provider.readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-default-location", "default-location.xml", 17080);
    }

    @Test
    void readsExplicitClasspathYamlLocation() {
        BootstrapConfiguration configuration = new BootstrapConfigurationReader(
                "classpath://file-provider-classpath.yml")
                .readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-classpath-yaml", "classpath-yaml.xml", 18080);
    }

    @Test
    void readsExplicitClasspathTomlLocation() {
        BootstrapConfiguration configuration = new BootstrapConfigurationReader(
                "classpath://file-provider-classpath.toml")
                .readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-classpath-toml", "classpath-toml.xml", 19080);
    }

    @Test
    void readsExplicitFilesystemYamlLocation() throws Exception {
        Path configFile = tempDir.resolve("orion.yml");
        Files.writeString(configFile, """
                bootstrap:
                  baseDir: /tmp/orion-file-yaml
                  logDir: /tmp/orion-file-logs
                  configuration:
                    path: file-yaml.xml
                transport:
                  http:
                    port: 28080
                """);

        BootstrapConfiguration configuration = new BootstrapConfigurationReader(configFile.toString())
                .readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-file-yaml", "file-yaml.xml", 28080);
        assertEquals("/tmp/orion-file-logs", configuration.getBootstrap().getLogDir());
    }

    @Test
    void readsExplicitFileUriYamlLocation() throws Exception {
        Path configFile = tempDir.resolve("orion-file-uri.yml");
        Files.writeString(configFile, """
                bootstrap:
                  baseDir: /tmp/orion-file-uri
                  configuration:
                    path: file-uri.xml
                transport:
                  http:
                    port: 28580
                """);

        BootstrapConfiguration configuration = new BootstrapConfigurationReader(configFile.toUri().toString())
                .readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-file-uri", "file-uri.xml", 28580);
    }

    @Test
    void readsExplicitFilesystemTomlLocation() throws Exception {
        Path configFile = tempDir.resolve("orion.toml");
        Files.writeString(configFile, """
                [bootstrap]
                baseDir = "/tmp/orion-file-toml"

                [bootstrap.configuration]
                path = "file-toml.xml"

                [transport.http]
                port = 29080
                """);

        BootstrapConfiguration configuration = new BootstrapConfigurationReader(configFile.toString())
                .readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-file-toml", "file-toml.xml", 29080);
    }

    @Test
    void readsExplicitS3Location() {
        RecordingS3Client client = new RecordingS3Client(yamlConfiguration(
                "/tmp/orion-s3",
                "s3.xml",
                33080));
        BootstrapConfigurationReader provider = providerFor(
                "s3://orion-config/env/orion.yml?endpoint=http://localhost:19000&region=us-east-1"
                        + "&accessKeyId=orion&secretAccessKey=file:/tmp/orion-secret",
                new S3ConfigurationLocationReader(client));

        BootstrapConfiguration configuration = provider.readConfiguration();

        assertConfiguration(configuration, "/tmp/orion-s3", "s3.xml", 33080);
        assertEquals("orion-config", client.bucket);
        assertEquals("env/orion.yml", client.key);
        assertEquals("http://localhost:19000", client.auth.get("endpoint"));
        assertEquals("us-east-1", client.auth.get("region"));
        assertEquals("orion", client.auth.get("accessKeyId"));
        assertEquals("file:/tmp/orion-secret", client.auth.get("secretAccessKey"));
    }

    @Test
    void rejectsMistypedOrIncompleteS3AuthBeforeAnyRequest() {
        Map<Map<String, String>, String> cases = Map.of(
                Map.of("regoin", "eu-central-1"), "regoin", Map.of("sessionToken", "env:TOKEN"), "accessKeyId");
        cases.forEach((auth, reason) -> {
            Map<String, String> parameters = new HashMap<>(auth);
            parameters.put("endpoint", "http://127.0.0.1:1");
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new AwsS3ObjectClient()
                    .readObject(new S3ConfigurationObject("bucket", "key", parameters))).getMessage().contains(reason));
        });
    }

    private static BootstrapConfigurationReader providerFor(String location, ConfigurationLocationReader reader) {
        return new BootstrapConfigurationReader(new String[]{location}, true, List.of(reader));
    }

    private static byte[] yamlConfiguration(String baseDir, String configurationPath, int httpPort) {
        return """
                bootstrap:
                  baseDir: %s
                  configuration:
                    path: %s
                transport:
                  http:
                    port: %d
                """.formatted(baseDir, configurationPath, httpPort).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] tomlConfiguration(String baseDir, String configurationPath, int httpPort) {
        return """
                [bootstrap]
                baseDir = "%s"

                [bootstrap.configuration]
                path = "%s"

                [transport.http]
                port = %d
                """.formatted(baseDir, configurationPath, httpPort).getBytes(StandardCharsets.UTF_8);
    }

    private static void assertConfiguration(
            BootstrapConfiguration configuration,
            String baseDir,
            String configurationPath,
            int httpPort) {
        assertEquals(baseDir, configuration.getBootstrap().getBaseDir());
        assertEquals(configurationPath, configuration.getBootstrap().getConfiguration().getPath());
        assertEquals(httpPort, configuration.getTransport().getHttp().getPort());
    }

    private static final class RecordingS3Client implements S3ObjectClient {
        private final byte[] content;
        private String bucket;
        private String key;
        private Map<String, String> auth;

        private RecordingS3Client(byte[] content) {
            this.content = content;
        }

        @Override
        public Optional<byte[]> readObject(S3ConfigurationObject object) {
            this.bucket = object.bucket();
            this.key = object.key();
            this.auth = object.auth();
            return Optional.of(content);
        }
    }
}
