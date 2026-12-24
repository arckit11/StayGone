package io.proofofdeletion.sample.copies;

import java.net.URI;
import java.time.Duration;
import java.util.UUID;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;

/** A text export of each ticket in S3-compatible storage, under a folder per user. */
class ObjectFiles implements CopyStore, AutoCloseable {

    private static final String BUCKET = "tickets";
    private static final Duration LIMIT = Duration.ofSeconds(3);

    private final S3Client s3;

    ObjectFiles(String url) {
        s3 = S3Client.builder()
                .endpointOverride(URI.create(url))
                .region(Region.US_EAST_1)
                // The disposable test store accepts any key.
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("pod", "pod-secret")))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .httpClient(UrlConnectionHttpClient.builder().connectionTimeout(LIMIT).socketTimeout(LIMIT).build())
                .overrideConfiguration(o -> o.retryStrategy(retry -> retry.maxAttempts(1)))
                .build();
    }

    @Override
    public String name() {
        return "s3";
    }

    @Override
    public void delete(UUID userId) {
        try {
            s3.listObjectsV2Paginator(list -> list.bucket(BUCKET).prefix(prefix(userId))).contents()
                    .forEach(found -> s3.deleteObject(delete -> delete.bucket(BUCKET).key(found.key())));
        } catch (NoSuchBucketException e) {
            // No bucket, so nothing of anyone's to remove.
        }
    }

    @Override
    public long count(UUID userId) {
        try {
            return s3.listObjectsV2Paginator(list -> list.bucket(BUCKET).prefix(prefix(userId))).contents()
                    .stream().count();
        } catch (NoSuchBucketException e) {
            return 0;
        }
    }

    private static String prefix(UUID userId) {
        return "users/" + userId + "/";
    }

    @Override
    public void close() {
        s3.close();
    }
}
