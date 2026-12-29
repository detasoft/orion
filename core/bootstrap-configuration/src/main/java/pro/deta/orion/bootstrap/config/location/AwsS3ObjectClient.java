package pro.deta.orion.bootstrap.config.location;

import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

final class AwsS3ObjectClient implements S3ObjectClient {
    @Override
    public Optional<byte[]> readObject(S3ConfigurationObject object) {
        try (S3Client client = createClient(object.auth())) {
            ResponseBytes<GetObjectResponse> response = client.getObjectAsBytes(GetObjectRequest.builder()
                    .bucket(object.bucket())
                    .key(object.key())
                    .build());
            return Optional.of(response.asByteArray());
        } catch (NoSuchBucketException | NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static S3Client createClient(Map<String, String> parameters) {
        Map<String, String> auth = new HashMap<>(parameters);
        String endpoint = auth.remove("endpoint");
        S3Auth parsed = S3Auth.parse(auth, System.getenv(), endpoint);
        var builder = S3Client.builder().region(Region.of(parsed.region()));
        boolean customEndpoint = parsed.endpoint() != null && !parsed.endpoint().isBlank();
        if (customEndpoint) builder.endpointOverride(URI.create(parsed.endpoint()));
        if (customEndpoint || parsed.pathStyleAccess()) builder.serviceConfiguration(s3Configuration(true));
        builder.credentialsProvider(parsed.credentials().orElseGet(DefaultCredentialsProvider::create));
        return builder.build();
    }

    private static S3Configuration s3Configuration(boolean pathStyleAccess) {
        return S3Configuration.builder()
                .pathStyleAccessEnabled(pathStyleAccess)
                .chunkedEncodingEnabled(false)
                .build();
    }
}
