package pro.deta.orion;

import org.junit.jupiter.api.Test;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;

import java.net.URI;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AppOptionsTest {
    @Test
    void forwardsBaseDirectoryWithSpacesToTheBackgroundServer() {
        for (String command : java.util.List.of("start", "restart")) {
            AppOptions options = AppOptions.parse(new String[]{command, "--base-dir", "local data/orion"});
            assertEquals(java.util.List.of("--base-dir", "local data/orion"), options.applicationArguments());
        }
        assertThrows(IllegalArgumentException.class, () -> AppOptions.parse(new String[]{"run", "--base-dir"}));
    }

    @Test
    void appliesBaseDirectoryAfterLoadingConfiguration() {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getBootstrap().setBaseDir("configured");
        AppOptions.parse(new String[]{"run", "--base-dir", "local data"}).applyOverrides(configuration);
        assertEquals("local data", configuration.getBootstrap().getBaseDir());
    }

    @Test
    void forwardsExplicitListenerOptionsToTheBackgroundServer() {
        String[] arguments = {"start", "--config", "config.yml", "--bind-address", "127.0.0.1",
                "--http-port", "8080", "--ssh-port", "2222", "--git-port", "9419"};

        assertEquals(java.util.List.of(arguments).subList(1, arguments.length),
                AppOptions.parse(arguments).applicationArguments());
        assertThrows(IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"run", "--http-port", "65536"}));
    }

    @Test
    void appliesOnlyTheProvidedListenerOverrides() {
        BootstrapConfiguration configuration = new BootstrapConfiguration();
        configuration.getBootstrap().setBaseDir("configured");
        BootstrapConfiguration.AppTransport transport = configuration.getTransport();
        transport.getHttp().setAddress("localhost");
        transport.getHttp().setPort(8123);
        transport.getSsh().setPort(2222);
        transport.getGit().setPort(9420);

        AppOptions.parse(new String[]{"run", "--bind-address", "127.0.0.1", "--http-port", "8080"})
                .applyOverrides(configuration);

        assertEquals("configured", configuration.getBootstrap().getBaseDir());

        assertEquals("127.0.0.1", transport.getHttp().getAddress());
        assertEquals("127.0.0.1", transport.getSsh().getAddress());
        assertEquals("127.0.0.1", transport.getGit().getAddress());
        assertEquals(8080, transport.getHttp().getPort());
        assertEquals(2222, transport.getSsh().getPort());
        assertEquals(9420, transport.getGit().getPort());
    }

    @Test
    void parsesConfigOptionWithSeparateValue() {
        AppOptions options = AppOptions.parse(new String[]{"--config", "/etc/orion/orion.yml"});

        assertEquals(AppOptions.Command.RUN, options.command());
        assertEquals("/etc/orion/orion.yml", options.configurationLocation());
        assertFalse(options.helpRequested());
    }

    @Test
    void parsesShortConfigOption() {
        AppOptions options = AppOptions.parse(new String[]{"-c", "classpath://config.toml"});

        assertEquals(AppOptions.Command.RUN, options.command());
        assertEquals("classpath://config.toml", options.configurationLocation());
    }

    @Test
    void parsesConfigOptionWithEqualsValue() {
        AppOptions options = AppOptions.parse(new String[]{"--config=config.yml"});

        assertEquals("config.yml", options.configurationLocation());
    }

    @Test
    void parsesHelpOption() {
        AppOptions options = AppOptions.parse(new String[]{"--help"});

        assertEquals(AppOptions.Command.RUN, options.command());
        assertTrue(options.helpRequested());
        assertNull(options.configurationLocation());
    }

    @Test
    void parsesRunCommandWithApplicationOptions() {
        AppOptions options = AppOptions.parse(new String[]{"run", "--config", "config.yml"});

        assertEquals(AppOptions.Command.RUN, options.command());
        assertEquals("config.yml", options.configurationLocation());
        assertEquals(java.util.List.of("--config", "config.yml"), options.applicationArguments());
    }

    @Test
    void parsesRootPasswordResetForDefaultAndExplicitRun() {
        for (String[] arguments : java.util.List.of(
                new String[]{"--reset-root-pass"},
                new String[]{"run", "--reset-root-pass"})) {
            AppOptions options = AppOptions.parse(arguments);

            assertEquals(AppOptions.Command.RUN, options.command());
            assertTrue(options.rootPasswordReset().enabled());
            assertTrue(options.applicationArguments().isEmpty());
        }
    }

    @Test
    void forwardsRootPasswordResetForServiceCommands() {
        for (String command : java.util.List.of("start", "restart")) {
            AppOptions options = AppOptions.parse(new String[]{command, "--reset-root-pass"});

            assertTrue(options.rootPasswordReset().enabled());
            assertEquals(java.util.List.of("--reset-root-pass"), options.applicationArguments());
        }
    }

    @Test
    void parsesRootPasswordFileAndForwardsItForServiceCommands() {
        assertNull(AppOptions.parse(new String[]{"run"}).rootPasswordReset().destination());
        for (String[] arguments : java.util.List.of(
                new String[]{"--root-pass-file", "/tmp/root.pass"},
                new String[]{"run", "--root-pass-file", "/tmp/root.pass"})) {
            AppOptions options = AppOptions.parse(arguments);

            assertEquals(Path.of("/tmp/root.pass"), options.rootPasswordFile());
            assertEquals(Path.of("/tmp/root.pass"), options.rootPasswordReset().destination());
            assertFalse(options.rootPasswordReset().enabled());
            assertTrue(options.applicationArguments().isEmpty());
        }
        for (String command : java.util.List.of("start", "restart")) {
            AppOptions options = AppOptions.parse(
                    new String[]{command, "--root-pass-file", "/tmp/root.pass"});

            assertEquals(java.util.List.of("--root-pass-file", "/tmp/root.pass"),
                    options.applicationArguments());
        }
    }

    @Test
    void rejectsDuplicateBlankOrUnsupportedRootPasswordFile() {
        IllegalArgumentException duplicate = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{
                        "--root-pass-file", "one.pass", "--root-pass-file", "two.pass"}));
        assertEquals("Root password file is already specified", duplicate.getMessage());

        IllegalArgumentException blank = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--root-pass-file", " "}));
        assertEquals("--root-pass-file must not be blank", blank.getMessage());

        IllegalArgumentException missing = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--root-pass-file"}));
        assertEquals("--root-pass-file requires a value", missing.getMessage());

        for (String command : java.util.List.of("stop", "status", "verify")) {
            assertThrows(IllegalArgumentException.class, () -> AppOptions.parse(
                    new String[]{command, "--root-pass-file", "one.pass"}, Map.of()));
        }
    }

    @Test
    void requestsBootstrapCreationOnlyWhenSpecifiedAndForwardsServiceFlag() {
        assertFalse(AppOptions.parse(new String[]{"run"}).createIfMissing());
        for (String[] arguments : java.util.List.of(
                new String[]{"--create-if-missing"},
                new String[]{"run", "--create-if-missing"})) {
            AppOptions options = AppOptions.parse(arguments);
            assertTrue(options.createIfMissing());
            assertTrue(options.applicationArguments().isEmpty());
        }
        for (String command : java.util.List.of("start", "restart")) {
            AppOptions options = AppOptions.parse(new String[]{command, "--create-if-missing"});
            assertTrue(options.createIfMissing());
            assertEquals(java.util.List.of("--create-if-missing"), options.applicationArguments());
        }
    }

    @Test
    void parsesStartCommandWithApplicationOptions() {
        AppOptions options = AppOptions.parse(new String[]{"start", "--config", "config.yml"});

        assertEquals(AppOptions.Command.START, options.command());
        assertEquals("config.yml", options.configurationLocation());
        assertEquals(java.util.List.of("--config", "config.yml"), options.applicationArguments());
    }

    @Test
    void parsesRestartCommandWithApplicationOptions() {
        AppOptions options = AppOptions.parse(new String[]{"restart", "--config=config.yml"});

        assertEquals(AppOptions.Command.RESTART, options.command());
        assertEquals("config.yml", options.configurationLocation());
        assertEquals(java.util.List.of("--config", "config.yml"), options.applicationArguments());
    }

    @Test
    void parsesStopCommand() {
        AppOptions options = AppOptions.parse(new String[]{"stop"});

        assertEquals(AppOptions.Command.STOP, options.command());
        assertTrue(options.applicationArguments().isEmpty());
    }

    @Test
    void parsesStatusCommand() {
        AppOptions options = AppOptions.parse(new String[]{"status"});

        assertEquals(AppOptions.Command.STATUS, options.command());
        assertTrue(options.applicationArguments().isEmpty());
    }

    @Test
    void parsesVerifyCommandOptions() {
        AppOptions options = AppOptions.parse(
                new String[]{
                        "verify",
                        "--artifact", "custom.jar",
                        "--key", "release.asc",
                        "--key-url", "https://example.com/key.asc",
                        "--fingerprint", "AB CD",
                        "--signature", "custom.jar.asc",
                        "--signature-url", "https://example.com/custom.jar.asc",
                        "--gpg", "/usr/local/bin/gpg"
                },
                Map.of()
        );

        assertEquals(AppOptions.Command.VERIFY, options.command());
        assertEquals(Path.of("custom.jar"), options.verificationArtifact());
        assertEquals(Path.of("release.asc"), options.releasePublicKey());
        assertEquals(URI.create("https://example.com/key.asc"), options.releasePublicKeyUrl());
        assertEquals("ABCD", options.normalizedReleaseKeyFingerprint());
        assertEquals(Path.of("custom.jar.asc"), options.releaseSignature());
        assertEquals(URI.create("https://example.com/custom.jar.asc"), options.releaseSignatureUrl());
        assertEquals("/usr/local/bin/gpg", options.gpgCommand());
    }

    @Test
    void usesVerifyEnvironmentDefaultsWhenCommandLineOptionsAreAbsent() {
        AppOptions options = AppOptions.parse(
                new String[]{"verify"},
                Map.of(
                        "ORION_RELEASE_PUBLIC_KEY", "env-release.asc",
                        "ORION_RELEASE_PUBLIC_KEY_URL", "https://example.com/env-key.asc",
                        "ORION_RELEASE_KEY_FINGERPRINT", "AA BB",
                        "ORION_RELEASE_SIGNATURE", "env.jar.asc",
                        "ORION_RELEASE_SIGNATURE_URL", "https://example.com/env.jar.asc",
                        "ORION_GPG", "gpg2"
                )
        );

        assertEquals(AppOptions.Command.VERIFY, options.command());
        assertNull(options.verificationArtifact());
        assertEquals(Path.of("env-release.asc"), options.releasePublicKey());
        assertEquals(URI.create("https://example.com/env-key.asc"), options.releasePublicKeyUrl());
        assertEquals("AABB", options.normalizedReleaseKeyFingerprint());
        assertEquals(Path.of("env.jar.asc"), options.releaseSignature());
        assertEquals(URI.create("https://example.com/env.jar.asc"), options.releaseSignatureUrl());
        assertEquals("gpg2", options.gpgCommand());
    }

    @Test
    void parsesVerifyHelpOption() {
        AppOptions options = AppOptions.parse(new String[]{"verify", "--help"}, Map.of());

        assertEquals(AppOptions.Command.VERIFY, options.command());
        assertTrue(options.helpRequested());
    }

    @Test
    void rootUsageShowsSingleCommandOverview() {
        String usage = AppOptions.usage();

        assertTrue(usage.contains("Usage: orion [command] [options]"));
        assertTrue(usage.contains("Commands:"));
        assertTrue(usage.contains("run"));
        assertTrue(usage.contains("start"));
        assertTrue(usage.contains("restart"));
        assertTrue(usage.contains("verify"));
        assertTrue(usage.contains("--reset-root-pass"));
        assertTrue(usage.contains("--create-if-missing"));
        assertTrue(usage.contains("Create missing orion.xml and key material."));
        assertTrue(usage.contains("--root-pass-file"));
        assertFalse(usage.contains("Usage: orion verify [options]"));
    }

    @Test
    void rejectsUnknownOption() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--verbose"}));

        assertEquals("Unknown option: --verbose", error.getMessage());
    }

    @Test
    void rejectsConfigWithoutValue() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--config"}));

        assertEquals("--config requires a value", error.getMessage());
    }

    @Test
    void rejectsDuplicateConfig() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--config", "one.yml", "--config", "two.yml"}));

        assertEquals("Configuration location is already specified", error.getMessage());
    }

    @Test
    void rejectsDuplicateRootPasswordReset() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--reset-root-pass", "--reset-root-pass"}));

        assertEquals("Root password reset is already requested", error.getMessage());
    }

    @Test
    void rejectsDuplicateOrUnsupportedBootstrapCreationFlag() {
        IllegalArgumentException duplicate = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"--create-if-missing", "--create-if-missing"}));
        assertEquals("Duplicate --create-if-missing option", duplicate.getMessage());
        for (String command : java.util.List.of("stop", "status", "verify")) {
            assertThrows(IllegalArgumentException.class,
                    () -> AppOptions.parse(new String[]{command, "--create-if-missing"}, Map.of()));
        }
    }

    @Test
    void rejectsRootPasswordResetForUnsupportedCommands() {
        for (String command : java.util.List.of("stop", "status", "verify")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> AppOptions.parse(new String[]{command, "--reset-root-pass"}, Map.of()));
        }
    }

    @Test
    void rejectsUnknownVerifyOption() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> AppOptions.parse(new String[]{"verify", "--config", "config.yml"}, Map.of()));

        assertEquals("Unknown verify option: --config", error.getMessage());
    }
}
