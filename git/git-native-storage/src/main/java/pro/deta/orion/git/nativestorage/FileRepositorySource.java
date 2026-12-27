package pro.deta.orion.git.nativestorage;

import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Properties;

/** File layout and metadata for opening native repositories, without an instance registry. */
final class FileRepositorySource implements GitStorage {
    private static final String DEFAULT_HEAD = "refs/heads/main";
    private static final String METADATA_FILE = "orion-native-repository.properties";
    private static final String NAME_PROPERTY = "name";
    private static final String DEFAULT_HEAD_PROPERTY = "defaultHead";

    private final Path rootDirectory;
    private final OrionEventManager events;

    FileRepositorySource(Path rootDirectory, OrionEventManager events) {
        this.rootDirectory = Objects.requireNonNull(rootDirectory, "rootDirectory").toAbsolutePath().normalize();
        this.events = Objects.requireNonNull(events, "events");
        createDirectories(this.rootDirectory);
    }

    @Override
    public OrionEventManager events() {
        return events;
    }

    @Override
    public boolean exists(RepositoryName name) {
        return Files.isRegularFile(repositoryKey(name).resolve(METADATA_FILE));
    }

    @Override
    public Result<NativeGitRepository> open(RepositoryName name) {
        return open(repositoryKey(name), name, events);
    }

    static Result<NativeGitRepository> open(Path directory, RepositoryName expected, OrionEventManager events) {
        if (!Files.isRegularFile(directory.resolve(METADATA_FILE))) {
            return new Result.Failure<>(Result.FailureCode.NOT_FOUND,
                    "Native repository does not exist: " + (expected == null ? directory : expected));
        }
        try {
            RepositoryMetadata metadata = readMetadata(directory);
            if (expected != null && !metadata.name().equals(expected)) {
                throw new IllegalArgumentException("Repository name does not match its directory: " + metadata.name());
            }
            return new Result.Success<>(NativeGitRepository.openLocal(
                    metadata.name(), directory, metadata.defaultHead(), events));
        } catch (UncheckedIOException | IllegalArgumentException | IllegalStateException failure) {
            return new Result.Failure<>(Result.FailureCode.GENERAL,
                    "Cannot open native repository: " + (expected == null ? directory : expected), failure);
        }
    }

    @Override
    public Result<NativeGitRepository> create(RepositoryName name) {
        return create(repositoryKey(name), name, events);
    }

    static Result<NativeGitRepository> create(Path directory, OrionEventManager events) {
        if (directory.getFileName() == null) {
            throw new IllegalArgumentException("A filesystem root cannot be a repository directory");
        }
        RepositoryName name;
        try {
            name = RepositoryName.fromGitPath(directory.getFileName().toString());
        } catch (IllegalArgumentException invalidName) {
            name = RepositoryName.parse("local");
        }
        return create(directory, name, events);
    }

    private static Result<NativeGitRepository> create(Path directory, RepositoryName name, OrionEventManager events) {
        createDirectories(directory);
        Properties properties = new Properties();
        properties.setProperty(NAME_PROPERTY, name.value());
        properties.setProperty(DEFAULT_HEAD_PROPERTY, DEFAULT_HEAD);
        try (Writer writer = Files.newBufferedWriter(directory.resolve(METADATA_FILE),
                StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            properties.store(writer, null);
        } catch (FileAlreadyExistsException exists) {
            return new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS,
                    "Native repository already exists: " + name.value());
        } catch (IOException error) {
            throw new UncheckedIOException("Failed to create native repository metadata", error);
        }
        return new Result.Success<>(NativeGitRepository.openLocal(name, directory, DEFAULT_HEAD, events));
    }

    @Override
    public void close() {
    }

    private static RepositoryMetadata readMetadata(Path directory) {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(directory.resolve(METADATA_FILE), StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException error) {
            throw new UncheckedIOException("Failed to read native repository metadata", error);
        }
        String name = properties.getProperty(NAME_PROPERTY);
        String defaultHead = properties.getProperty(DEFAULT_HEAD_PROPERTY, DEFAULT_HEAD);
        if (name == null) {
            throw new IllegalStateException("Native repository metadata is missing a name");
        }
        RepositoryName canonicalName = RepositoryName.parse(name);
        if (!canonicalName.value().equals(name)) {
            throw new IllegalArgumentException("Native repository metadata name is not canonical: " + name);
        }
        return new RepositoryMetadata(canonicalName, defaultHead);
    }

    @Override
    public Path repositoryKey(RepositoryName name) {
        String id = HexFormat.of().formatHex(GitHashAlgorithm.SHA256.newDigest()
                .digest(name.value().getBytes(StandardCharsets.UTF_8)));
        return rootDirectory.resolve(id);
    }

    private static void createDirectories(Path path) {
        try {
            Files.createDirectories(path);
        } catch (IOException error) {
            throw new UncheckedIOException("Failed to create directory: " + path, error);
        }
    }

    private record RepositoryMetadata(RepositoryName name, String defaultHead) {
    }
}
