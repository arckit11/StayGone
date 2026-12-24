package io.proofofdeletion.runner;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/** The runner's own client for S3-compatible storage. */
public final class ObjectStorage implements AutoCloseable {

    public record Version(String bucket, String key, String id) {
    }

    private final S3Client s3;

    private ObjectStorage(S3Client s3) {
        this.s3 = s3;
    }

    /** The disposable test store of the bundled stack, which accepts any key. */
    public static ObjectStorage open(String url) {
        return open(url, "pod", "pod-secret");
    }

    public static ObjectStorage open(String url, String accessKey, String secretKey) {
        return new ObjectStorage(S3Client.builder()
                .endpointOverride(URI.create(url))
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .forcePathStyle(true)
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .httpClient(UrlConnectionHttpClient.builder().connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(30)).build())
                .build());
    }

    public List<String> buckets() {
        return s3.listBuckets().buckets().stream().map(bucket -> bucket.name()).toList();
    }

    public List<Version> versions(String bucket) {
        var versions = new ArrayList<Version>();
        s3.listObjectVersionsPaginator(list -> list.bucket(bucket)).versions()
                .forEach(found -> versions.add(new Version(bucket, found.key(), found.versionId())));
        return versions;
    }

    /** Empty if it has been deleted since it was listed. */
    public Optional<byte[]> read(Version version) {
        try {
            return Optional.of(s3.getObjectAsBytes(get -> {
                get.bucket(version.bucket()).key(version.key());
                if (version.id() != null && !version.id().equals("null")) {
                    get.versionId(version.id());
                }
            }).asByteArray());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        }
    }

    /** Empties every bucket, old versions included. Test stacks only. */
    void clear() {
        for (String bucket : buckets()) {
            for (var version : versions(bucket)) {
                s3.deleteObject(delete -> {
                    delete.bucket(version.bucket()).key(version.key());
                    if (version.id() != null && !version.id().equals("null")) {
                        delete.versionId(version.id());
                    }
                });
            }
        }
    }

    @Override
    public void close() {
        s3.close();
    }
}
