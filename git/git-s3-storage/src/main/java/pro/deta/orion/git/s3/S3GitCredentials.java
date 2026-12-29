package pro.deta.orion.git.s3;

import pro.deta.orion.bootstrap.config.location.S3Auth;
import pro.deta.orion.event.OrionEventManager;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.proxy.GitStorageCredentials;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;

import java.util.Optional;

/** S3 authentication with an optional custom endpoint. Region alone uses the default AWS credential chain. */
public final class S3GitCredentials implements GitStorageCredentials {
    private final String endpoint;
    private final S3Auth auth;

    public S3GitCredentials(String region) {
        this(null, new S3Auth(region, false, Optional.empty()));
    }

    public S3GitCredentials(String region, String accessKey, String secretKey) {
        this(region, accessKey, secretKey, null);
    }

    public S3GitCredentials(String region, String accessKey, String secretKey, String endpoint) {
        this(endpoint, new S3Auth(region, false, Optional.of(
                StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))));
    }

    public S3GitCredentials(String endpoint, S3Auth auth) {
        this.endpoint = endpoint;
        this.auth = java.util.Objects.requireNonNull(auth);
    }

    @Override
    public GitStorage storage(String location, OrionEventManager events) {
        return S3RepositorySource.standalone(location, endpoint, auth, events);
    }
}
