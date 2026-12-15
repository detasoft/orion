package pro.deta.orion;

import pro.deta.orion.acl.RootPasswordReset;
import pro.deta.orion.bootstrap.config.BootstrapConfiguration;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

record AppOptions(
        Command command,
        String configurationLocation,
        boolean helpRequested,
        boolean resetRootPassword,
        boolean createIfMissing,
        Path rootPasswordFile,
        Map<String, String> overrides,
        List<String> applicationArguments,
        Path verificationArtifact,
        Path releasePublicKey,
        URI releasePublicKeyUrl,
        String releaseKeyFingerprint,
        Path releaseSignature,
        URI releaseSignatureUrl,
        String gpgCommand
) {
    private static final URI DEFAULT_RELEASE_PUBLIC_KEY_URL =
            URI.create("https://www.deta-it.com/.well-known/orion/release.asc");

    static AppOptions parse(String[] args) {
        return parse(args, System.getenv());
    }

    static AppOptions parse(String[] args, Map<String, String> environment) {
        Objects.requireNonNull(args, "args");
        Objects.requireNonNull(environment, "environment");

        if (args.length > 0) {
            if ("verify".equals(args[0])) {
                return parseVerify(args, 1, environment);
            }
            if ("run".equals(args[0])) {
                return parseRun(Command.RUN, args, 1);
            }
            if ("start".equals(args[0])) {
                return parseRun(Command.START, args, 1);
            }
            if ("restart".equals(args[0])) {
                return parseRun(Command.RESTART, args, 1);
            }
            if ("stop".equals(args[0])) {
                return parseServiceCommand(Command.STOP, args, 1);
            }
            if ("status".equals(args[0])) {
                return parseServiceCommand(Command.STATUS, args, 1);
            }
            if ("help".equals(args[0])) {
                return commandOptions(Command.RUN, null, true, false, false, null, Map.of());
            }
        }

        return parseRun(Command.RUN, args, 0);
    }

    static String usage() {
        return """
                Usage: orion [command] [options]

                Commands:
                  run       Start Orion in the current JVM (default).
                  start     Start Orion as a background service.
                  stop      Stop the background service.
                  status    Show background service status.
                  restart   Restart the background service.
                  verify    Verify the release artifact signature.

                Options for run, start, and restart:
                  -c, --config <location>  Read configuration from a file path or classpath:// resource.
                  --reset-root-pass        Generate and persist a new privileged root password.
                  --create-if-missing      Create key material on first start only when explicitly requested.
                  --root-pass-file <path>  Write the generated root password to an owner-only file
                                           instead of printing it.
                  --base-dir <path>        Override the bootstrap data directory.
                  --bind-address <host>    Override the bind address of the HTTP, SSH, and Git listeners.
                  --http-port <port>       Override the HTTP listening port.
                  --ssh-port <port>        Override the SSH listening port.
                  --git-port <port>        Override the Git listening port.
                  -h, --help               Show this help.

                Use "orion verify --help" for signature verification options.
                """;
    }

    static String verifyUsage() {
        return """
                Usage: orion verify [options]

                Options:
                  --fingerprint VALUE   Expected release signing key fingerprint.
                  --key PATH            Local ASCII-armored release public key.
                  --key-url URL         Release public key URL.
                  --signature PATH      Local detached signature.
                  --signature-url URL   Detached signature URL.
                  --artifact PATH       Artifact to verify, defaults to the current executable jar.
                  --gpg PATH            gpg executable, defaults to gpg.
                  -h, --help            Show this help.
                """;
    }

    String normalizedReleaseKeyFingerprint() {
        return normalizeFingerprint(releaseKeyFingerprint);
    }

    static String normalizeFingerprint(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
    }

    private static AppOptions parseRun(Command command, String[] args, int startIndex) {
        String configurationLocation = null;
        boolean helpRequested = false;
        boolean resetRootPassword = false;
        boolean createIfMissing = false;
        Path rootPasswordFile = null;
        Map<String, String> overrides = new LinkedHashMap<>();
        for (int i = startIndex; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--help", "-h" -> helpRequested = true;
                case "--reset-root-pass" -> {
                    if (resetRootPassword) {
                        throw new IllegalArgumentException("Root password reset is already requested");
                    }
                    resetRootPassword = true;
                }
                case "--create-if-missing" -> {
                    if (createIfMissing) {
                        throw new IllegalArgumentException("Key material creation is already requested");
                    }
                    createIfMissing = true;
                }
                case "--base-dir", "--bind-address" -> overrides.put(arg, requireValue(args, ++i, arg));
                case "--http-port", "--ssh-port", "--git-port" -> {
                    int port = parsePort(requireValue(args, ++i, arg), arg);
                    overrides.put(arg, Integer.toString(port));
                }
                case "--root-pass-file" -> {
                    if (rootPasswordFile != null) {
                        throw new IllegalArgumentException("Root password file is already specified");
                    }
                    rootPasswordFile = Path.of(requireValue(args, ++i, arg));
                }
                case "--config", "-c" -> {
                    i++;
                    if (i >= args.length) {
                        throw new IllegalArgumentException(arg + " requires a value");
                    }
                    configurationLocation = setConfigurationLocation(configurationLocation, args[i]);
                }
                default -> {
                    if (arg.startsWith("--config=")) {
                        configurationLocation = setConfigurationLocation(
                                configurationLocation,
                                arg.substring("--config=".length()));
                    } else {
                        throw new IllegalArgumentException("Unknown option: " + arg);
                    }
                }
            }
        }

        return commandOptions(
                command,
                configurationLocation,
                helpRequested,
                resetRootPassword,
                createIfMissing,
                rootPasswordFile, overrides);
    }

    private static AppOptions parseServiceCommand(Command command, String[] args, int startIndex) {
        boolean helpRequested = false;

        for (int i = startIndex; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--help", "-h" -> helpRequested = true;
                default -> throw new IllegalArgumentException("Unknown option: " + arg);
            }
        }

        return commandOptions(command, null, helpRequested, false, false, null, Map.of());
    }

    private static AppOptions parseVerify(String[] args, int startIndex, Map<String, String> environment) {
        Path artifact = null;
        Path publicKey = optionalPath(environment.get("ORION_RELEASE_PUBLIC_KEY"));
        URI publicKeyUrl = optionalUri(environment.get("ORION_RELEASE_PUBLIC_KEY_URL"), DEFAULT_RELEASE_PUBLIC_KEY_URL);
        String expectedFingerprint = blankToNull(environment.get("ORION_RELEASE_KEY_FINGERPRINT"));
        Path signature = optionalPath(environment.get("ORION_RELEASE_SIGNATURE"));
        URI signatureUrl = optionalUri(environment.get("ORION_RELEASE_SIGNATURE_URL"), null);
        String gpgCommand = valueOrDefault(environment.get("ORION_GPG"), "gpg");
        boolean helpRequested = false;

        for (int i = startIndex; i < args.length; i++) {
            String arg = args[i];
            switch (arg) {
                case "--help", "-h" -> helpRequested = true;
                case "--artifact" -> artifact = Path.of(requireValue(args, ++i, arg));
                case "--key" -> publicKey = Path.of(requireValue(args, ++i, arg));
                case "--key-url" -> publicKeyUrl = URI.create(requireValue(args, ++i, arg));
                case "--fingerprint" -> expectedFingerprint = requireValue(args, ++i, arg);
                case "--signature" -> signature = Path.of(requireValue(args, ++i, arg));
                case "--signature-url" -> signatureUrl = URI.create(requireValue(args, ++i, arg));
                case "--gpg" -> gpgCommand = requireValue(args, ++i, arg);
                default -> throw new IllegalArgumentException("Unknown verify option: " + arg);
            }
        }

        return new AppOptions(
                Command.VERIFY,
                null,
                helpRequested,
                false,
                false,
                null,
                Map.of(),
                List.of(),
                artifact,
                publicKey,
                publicKeyUrl,
                expectedFingerprint,
                signature,
                signatureUrl,
                gpgCommand
        );
    }

    KeyMaterialCreation keyMaterialCreation() {
        return new KeyMaterialCreation(createIfMissing);
    }

    RootPasswordReset rootPasswordReset() {
        return new RootPasswordReset(resetRootPassword, rootPasswordFile);
    }

    private static AppOptions commandOptions(
            Command command,
            String configurationLocation,
            boolean helpRequested,
            boolean resetRootPassword,
            boolean createIfMissing,
            Path rootPasswordFile,
            Map<String, String> overrides) {
        return new AppOptions(
                command,
                configurationLocation,
                helpRequested,
                resetRootPassword,
                createIfMissing,
                rootPasswordFile,
                Map.copyOf(overrides),
                applicationArguments(command, configurationLocation, resetRootPassword, createIfMissing,
                        rootPasswordFile, overrides),
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
    }

    private static List<String> applicationArguments(
            Command command,
            String configurationLocation,
            boolean resetRootPassword,
            boolean createIfMissing,
            Path rootPasswordFile,
            Map<String, String> overrides) {
        List<String> arguments = new ArrayList<>();
        if (configurationLocation != null) {
            arguments.add("--config");
            arguments.add(configurationLocation);
        }
        if (resetRootPassword && (command == Command.START || command == Command.RESTART)) {
            arguments.add("--reset-root-pass");
        }
        if (createIfMissing && (command == Command.START || command == Command.RESTART)) {
            arguments.add("--create-if-missing");
        }
        if (rootPasswordFile != null && (command == Command.START || command == Command.RESTART)) {
            arguments.add("--root-pass-file");
            arguments.add(rootPasswordFile.toString());
        }
        overrides.forEach((name, value) -> {
            arguments.add(name);
            arguments.add(value);
        });
        return List.copyOf(arguments);
    }

    void applyOverrides(BootstrapConfiguration configuration) {
        if (overrides.containsKey("--base-dir")) {
            configuration.getBootstrap().setBaseDir(overrides.get("--base-dir"));
        }
        BootstrapConfiguration.AppTransport transport = configuration.getTransport();
        String address = overrides.get("--bind-address");
        if (address != null) {
            transport.setDefaultAddress(address);
            transport.getHttp().setAddress(address);
            transport.getSsh().setAddress(address);
            transport.getGit().setAddress(address);
        }
        if (overrides.containsKey("--http-port")) {
            transport.getHttp().setPort(Integer.parseInt(overrides.get("--http-port")));
        }
        if (overrides.containsKey("--ssh-port")) {
            transport.getSsh().setPort(Integer.parseInt(overrides.get("--ssh-port")));
        }
        if (overrides.containsKey("--git-port")) {
            transport.getGit().setPort(Integer.parseInt(overrides.get("--git-port")));
        }
    }

    private static int parsePort(String value, String option) {
        try {
            int port = Integer.parseInt(value);
            if (port >= 1 && port <= 65535) {
                return port;
            }
        } catch (NumberFormatException ignored) {
            // Use the same CLI error for invalid numbers and out-of-range values.
        }
        throw new IllegalArgumentException(option + " must be a port number between 1 and 65535");
    }

    private static String setConfigurationLocation(String currentValue, String nextValue) {
        if (currentValue != null) {
            throw new IllegalArgumentException("Configuration location is already specified");
        }
        if (nextValue == null || nextValue.isBlank()) {
            throw new IllegalArgumentException("Configuration location must not be blank");
        }
        return nextValue;
    }

    private static String requireValue(String[] args, int index, String option) {
        if (index >= args.length) {
            throw new IllegalArgumentException(option + " requires a value");
        }
        String value = args[index];
        if (value.isBlank()) {
            throw new IllegalArgumentException(option + " must not be blank");
        }
        return value;
    }

    private static Path optionalPath(String value) {
        String normalized = blankToNull(value);
        return normalized == null ? null : Path.of(normalized);
    }

    private static URI optionalUri(String value, URI defaultValue) {
        String normalized = blankToNull(value);
        return normalized == null ? defaultValue : URI.create(normalized);
    }

    private static String valueOrDefault(String value, String defaultValue) {
        String normalized = blankToNull(value);
        return normalized == null ? defaultValue : normalized;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    enum Command {
        RUN,
        START,
        STOP,
        STATUS,
        RESTART,
        VERIFY
    }
}
