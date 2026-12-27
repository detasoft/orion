package pro.deta.orion.git.s3;

import lombok.extern.slf4j.Slf4j;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.util.Result;

import pro.deta.orion.config.ConfigurationSecrets;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.schema.orion.v2.Connection;
import pro.deta.orion.schema.orion.v2.ConnectionReference;
import pro.deta.orion.schema.orion.v2.OrionDocument;
import pro.deta.orion.schema.orion.v2.OrganizationId;
import pro.deta.orion.schema.orion.v2.RepositoryAddress;
import pro.deta.orion.schema.orion.v2.S3StorageBinding;
import pro.deta.orion.schema.orion.v2.ConfigurationSecret;
import pro.deta.orion.schema.orion.v2.ConfigurationScope;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/** Opens existing repositories and registers their storage for subsequent access and explicit creation. */
@Slf4j
public final class GitProjectConfiguration {
    private final GitStorage defaultStorage;
    private final S3Transport client;
    private final OrionEventManager events;
    private final GitRepositories repositories;
    private final ConfigurationSecrets secrets;
    private final Map<Binding, GitStorage> sources = new HashMap<>();

    public GitProjectConfiguration(GitStorage defaultStorage, S3Transport client, OrionEventManager events,
            GitRepositories repositories, ConfigurationSecrets secrets) {
        this.defaultStorage = defaultStorage;
        this.client = client;
        this.events = events;
        this.repositories = repositories;
        this.secrets = secrets;
    }

    public synchronized void apply(OrionDocument document, Predicate<String> bootstrapRepository) {
        Map<String, GitStorage> projects = new HashMap<>();
        for (OrionDocument.Organization organization : document.organizations()) {
            for (OrionDocument.Team team : organization.teams()) {
                for (OrionDocument.Repository repository : team.repositories()) {
                    String name = new RepositoryAddress(organization.id(), team.id(), repository.id())
                            .toString();
                    if (repository.storage().isEmpty()) {
                        projects.put(name, defaultStorage);
                        continue;
                    }
                    if (name.startsWith("proxy/") || name.startsWith("bootstrap/")
                            || bootstrapRepository.test(name)) {
                        throw new IllegalArgumentException(
                                "Bootstrap and proxy repositories must use the default storage");
                    }
                    S3StorageBinding storage = repository.storage().orElseThrow();
                    Optional<OrganizationId> owner =
                            storage.connection().scope() == ConnectionReference.Scope.SYSTEM
                            ? Optional.empty() : Optional.of(organization.id());
                    List<Connection> connections = owner.isEmpty() ? document.system().connections()
                            : organization.connections();
                    Connection.S3 connection = (Connection.S3) OrionDocument.findConnection(connections,
                            storage.connection().name());
                    List<ConfigurationSecret> entries = owner.isEmpty() ? document.system().secrets()
                            : organization.secrets();
                    Binding binding = new Binding(owner.map(ConfigurationScope::organization), connection,
                            S3RepositorySource.parseLocation(storage.location().toString()),
                            secret(entries, connection.secretKey()), secret(entries, connection.sessionToken()));
                    projects.put(name, sources.computeIfAbsent(binding,
                            key -> source(key, storage.location().toString())));
                }
            }
        }
        repositories.replaceStorageBindings(projects);
        projects.forEach((name, storage) -> repositories.open(name, storage).onFailure(failure -> {
            if (failure.code() != Result.FailureCode.NOT_FOUND) {
                log.warn("Cannot open Git repository {} during configuration, will retry on access", name);
            }
        }));
    }

    private static Optional<ConfigurationSecret> secret(List<ConfigurationSecret> entries, Optional<String> id) {
        if (id.isEmpty()) return Optional.empty();
        for (ConfigurationSecret entry : entries) {
            if (entry.id().equals(id.get())) return Optional.of(entry);
        }
        throw new IllegalArgumentException("Unknown S3 secret reference");
    }

    private GitStorage source(Binding binding, String location) {
        Connection.S3 definition = binding.connection();
        Optional<AwsCredentialsProvider> provider = binding.key().map(key -> () -> credentials(binding, key));
        return client.operation(() -> S3RepositorySource.shared(location, client,
                client.overrides(definition.endpoint().map(Object::toString).orElse(null),
                        definition.region(), definition.pathStyleAccess(), provider), events));
    }

    private AwsCredentials credentials(Binding binding, ConfigurationSecret secret) {
        char[] key = secrets.decrypt(binding.owner(), secret);
        char[] token = new char[0];
        try {
            String id = binding.connection().accessKeyId().orElseThrow();
            if (binding.token().isEmpty()) return AwsBasicCredentials.create(id, new String(key));
            token = secrets.decrypt(binding.owner(), binding.token().orElseThrow());
            return AwsSessionCredentials.create(id, new String(key), new String(token));
        } finally {
            Arrays.fill(key, '\0');
            Arrays.fill(token, '\0');
        }
    }

    private record Binding(Optional<ConfigurationScope> owner, Connection.S3 connection,
            S3RepositorySource.Location location, Optional<ConfigurationSecret> key,
            Optional<ConfigurationSecret> token) {}
}
