package pro.deta.orion.git.s3;

import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.bootstrap.config.location.S3Auth;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.parser.v2.data.GitHashAlgorithm;
import pro.deta.orion.git.parser.v2.id.RefId;
import pro.deta.orion.schema.orion.v2.RepositoryName;
import pro.deta.orion.util.Result;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Opens S3 repositories and owns its transport only when configured standalone. */
public final class S3RepositorySource implements GitStorage {
    private static final String METADATA_FILE = "orion-native-repository.properties";
    private static final String DEFAULT_HEAD = "refs/heads/main";
    private static final int MAX_METADATA_BYTES = 8192;

    private final String bucket;
    private final String prefix;
    private final S3Transport transport;
    private final AwsRequestOverrideConfiguration overrides;
    private final boolean ownsTransport;
    private final OrionEventManager events;
    private final AtomicBoolean closed = new AtomicBoolean();

    S3RepositorySource(String bucket, String prefix, S3Transport transport,
            AwsRequestOverrideConfiguration overrides, OrionEventManager events) {
        this(bucket, prefix, transport, overrides, false, events);
    }

    private S3RepositorySource(String bucket, String prefix, S3Transport transport,
            AwsRequestOverrideConfiguration overrides, boolean ownsTransport, OrionEventManager events) {
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        this.prefix = Objects.requireNonNull(prefix, "prefix");
        this.transport = Objects.requireNonNull(transport, "transport");
        this.overrides = Objects.requireNonNull(overrides, "request configuration");
        this.ownsTransport = ownsTransport;
        this.events = Objects.requireNonNull(events, "events");
    }

    public static S3RepositorySource standalone(String location, String endpoint,
            Map<String, String> auth, Map<String, String> environment, OrionEventManager events) {
        S3Transport transport = new S3Transport();
        try {
            return configured(location, endpoint, auth, environment, transport, true, events);
        } catch (RuntimeException failure) {
            transport.close();
            throw failure;
        }
    }

    public static S3RepositorySource shared(String location, String endpoint,
            Map<String, String> auth, Map<String, String> environment, S3Transport transport, OrionEventManager events) {
        return configured(location, endpoint, auth, environment, transport, false, events);
    }

    private static S3RepositorySource configured(String location, String endpoint,
            Map<String, String> auth, Map<String, String> environment, S3Transport transport,
            boolean ownsTransport, OrionEventManager events) {
        Location selected = parseLocation(location);
        S3Auth parsed = S3Auth.parse(Objects.requireNonNull(auth, "auth"),
                Objects.requireNonNull(environment, "environment"));
        AwsRequestOverrideConfiguration overrides = transport.overrides(endpoint,
                parsed.region(), parsed.pathStyleAccess(), parsed.credentials());
        return new S3RepositorySource(selected.bucket(), selected.prefix(), transport, overrides,
                ownsTransport, events);
    }

    static S3RepositorySource shared(String location, S3Transport transport,
            AwsRequestOverrideConfiguration overrides, OrionEventManager events) {
        Location selected = parseLocation(location);
        return new S3RepositorySource(selected.bucket(), selected.prefix(), transport, overrides, events);
    }

    public static void validateLocation(String location) {
        parseLocation(location);
    }

    @Override
    public OrionEventManager events() {
        return events;
    }

    @Override
    public boolean exists(RepositoryName repositoryName) {
        return operation(() -> existsUnchecked(repositoryName));
    }

    private boolean existsUnchecked(RepositoryName repositoryName) {
        String name = repositoryName.value();
        try {
            return readName(key(name)) != null;
        } catch (IOException | SdkException failure) {
            throw storageFailure("Cannot check S3 repository metadata", failure);
        }

    }

    @Override
    public Result<NativeGitRepository> open(RepositoryName repositoryName) {
        return operation(() -> openUnchecked(repositoryName));
    }

    private Result<NativeGitRepository> openUnchecked(RepositoryName repositoryName) {
        String name = repositoryName.value();
        try {
            RepositoryMetadata metadata = readMetadata(key(name));
            return metadata == null
                    ? new Result.Failure<>(Result.FailureCode.NOT_FOUND,
                            "S3 repository does not exist: " + name)
                    : new Result.Success<>(repository(metadata.name(), metadata.initialHead()));
        } catch (IOException | SdkException | IllegalStateException failure) {
            return new Result.Failure<>(Result.FailureCode.GENERAL,
                    "Cannot read S3 repository metadata", failure);
        }

    }

    @Override
    public Result<NativeGitRepository> create(RepositoryName repositoryName) {
        return operation(() -> createUnchecked(repositoryName));
    }

    private Result<NativeGitRepository> createUnchecked(RepositoryName repositoryName) {
        String name = repositoryName.value();
        Properties properties = new Properties();
        properties.setProperty("name", name);
        properties.setProperty("defaultHead", DEFAULT_HEAD);
        try {
            StringWriter writer = new StringWriter();
            properties.store(writer, null);
            byte[] content = writer.toString().getBytes(StandardCharsets.UTF_8);
            if (content.length > MAX_METADATA_BYTES) {
                throw new IllegalArgumentException("S3 repository metadata is too large");
            }
            transport.client().putObject(request -> request.overrideConfiguration(overrides).bucket(bucket).key(key(name))
                    .ifNoneMatch("*").contentType("text/plain; charset=utf-8"), RequestBody.fromBytes(content));
            return new Result.Success<>(repository(name, new RefId(DEFAULT_HEAD)));
        } catch (S3Exception failure) {
            if (failure.statusCode() == 412 && "PreconditionFailed".equals(errorCode(failure))) {
                return new Result.Failure<>(Result.FailureCode.FILE_ALREADY_EXISTS,
                        "S3 repository already exists: " + name);
            }
            return new Result.Failure<>(Result.FailureCode.GENERAL,
                    "Cannot create S3 repository metadata", failure);
        } catch (IOException | SdkException | IllegalStateException failure) {
            return new Result.Failure<>(Result.FailureCode.GENERAL,
                    "Cannot create S3 repository metadata", failure);
        }

    }

    private String readName(String key) throws IOException {
        RepositoryMetadata metadata = readMetadata(key);
        return metadata == null ? null : metadata.name();
    }

    private RepositoryMetadata readMetadata(String key) throws IOException {
        try {
            byte[] content = transport.client().getObject(request -> request.overrideConfiguration(overrides)
                    .bucket(bucket).key(key), (response, input) -> {
                byte[] bytes = input.readNBytes(MAX_METADATA_BYTES + 1);
                if (bytes.length > MAX_METADATA_BYTES) {
                    input.abort();
                    throw new IOException("S3 repository metadata is too large");
                }
                return bytes;
            });
            Properties properties = new Properties();
            properties.load(new StringReader(new String(content, StandardCharsets.UTF_8)));
            String name = properties.getProperty("name");
            String initialHead = properties.getProperty("defaultHead");
            if (name == null || initialHead == null || !RepositoryName.parse(name).value().equals(name)
                    || !key(name).equals(key)) {
                throw new IOException("Invalid S3 repository metadata");
            }
            RefId ref = new RefId(initialHead);
            ref.requireFullName();
            return new RepositoryMetadata(name, ref);
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404 && "NoSuchKey".equals(errorCode(failure))) {
                return null;
            }
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new IOException("Invalid S3 repository metadata", failure);
        }
    }

    private NativeGitRepository repository(String name, RefId initialHead) throws IOException {
        String metadataKey = key(name);
        S3RepositoryObjects objects = new S3RepositoryObjects(transport, () -> overrides, bucket,
                metadataKey.substring(0, metadataKey.length() - METADATA_FILE.length()));
        return new NativeGitRepository(name, new S3GitStorageApi(objects),
                new S3GitIndexApi(objects, initialHead), events);
    }

    private record RepositoryMetadata(String name, RefId initialHead) {}

    private String key(String name) {
        return prefix + HexFormat.of().formatHex(GitHashAlgorithm.SHA256.newDigest()
                .digest(name.getBytes(StandardCharsets.UTF_8))) + "/" + METADATA_FILE;
    }

    private static String errorCode(S3Exception failure) {
        return failure.awsErrorDetails() == null ? "" : failure.awsErrorDetails().errorCode();
    }

    private static UncheckedIOException storageFailure(String message, Exception failure) {
        return new UncheckedIOException(message, new IOException(message, failure));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true) && ownsTransport) transport.close();
    }

    private <T> T operation(Supplier<T> action) {
        return transport.operation(() -> {
            if (closed.get()) throw new IllegalStateException("S3 repository source is closed");
            return action.get();
        });
    }

    static Location parseLocation(String location) {
        URI uri = uri(location, "storage location");
        String host = uri.getHost();
        if (!"s3".equalsIgnoreCase(uri.getScheme()) || host == null
                || !host.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
                || host.contains("..") || uri.getUserInfo() != null || uri.getPort() != -1
                || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("S3 storage location must be s3://bucket/prefix");
        }
        String path = uri.getPath();
        String configuredPrefix = path == null || path.isEmpty() ? "" : path.substring(1);
        if (configuredPrefix.startsWith("/")) {
            throw new IllegalArgumentException("Invalid S3 repository prefix");
        }
        if (configuredPrefix.endsWith("/")) {
            configuredPrefix = configuredPrefix.substring(0, configuredPrefix.length() - 1);
        }
        if (!configuredPrefix.isEmpty()) {
            for (String segment : configuredPrefix.split("/", -1)) {
                if (segment.isBlank() || segment.equals(".") || segment.equals("..")
                        || segment.contains("\\") || segment.chars().anyMatch(Character::isISOControl)) {
                    throw new IllegalArgumentException("Invalid S3 repository prefix");
                }
            }
        }
        String prefix = configuredPrefix.isEmpty() ? "" : configuredPrefix + "/";
        if ((prefix + "0".repeat(64) + "/indexes/" + "0".repeat(36) + ".index")
                .getBytes(StandardCharsets.UTF_8).length > 1024) {
            throw new IllegalArgumentException("S3 repository prefix is too long");
        }
        return new Location(host, prefix);
    }

    private static URI uri(String value, String label) {
        try {
            return URI.create(Objects.requireNonNull(value));
        } catch (IllegalArgumentException | NullPointerException failure) {
            throw new IllegalArgumentException("Invalid S3 " + label);
        }
    }

    record Location(String bucket, String prefix) {
    }
}
