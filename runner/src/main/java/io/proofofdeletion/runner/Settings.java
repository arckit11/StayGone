package io.proofofdeletion.runner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Where the system under test is. The defaults are the bundled stack in deploy/compose.yaml.
 *
 * @param stores the stores the app copies into beyond PostgreSQL, Kafka, Redis and Qdrant
 */
public record Settings(String appUrl, String indexerUrl, String appDbUrl, String guardDbUrl, String dbUser,
                       String dbPassword, String kafka, String redisHost, int redisPort, String qdrantUrl,
                       String mongoUrl, String elasticsearchUrl, String s3Url, String chromaUrl, String toxiproxyUrl,
                       String masterKey, Path composeFile, List<String> stores) {

    /** In the order they are reported. Each has a container of the same name, except pgvector. */
    public static final List<String> OPTIONAL_STORES = List.of("pgvector", "mongodb", "elasticsearch", "s3",
            "chroma");

    /** @param stores "all", "core" for none of the optional stores, or some of their names */
    public static List<String> parseStores(String stores) {
        if (stores == null || stores.equals("all")) {
            return OPTIONAL_STORES;
        }
        if (stores.equals("core") || stores.isEmpty()) {
            return List.of();
        }
        var named = new ArrayList<>(Arrays.asList(stores.split(",")));
        if (!OPTIONAL_STORES.containsAll(named)) {
            throw new IllegalArgumentException("Unknown store in " + stores + "; known: " + OPTIONAL_STORES);
        }
        return OPTIONAL_STORES.stream().filter(named::contains).toList();
    }

    public static Settings bundled(Path repository, List<String> stores) {
        return new Settings(
                "http://127.0.0.1:46080",
                "http://127.0.0.1:46081",
                "jdbc:postgresql://127.0.0.1:46432/app",
                "jdbc:postgresql://127.0.0.1:46432/guard",
                "pod", "pod",
                "localhost:46092",
                "127.0.0.1", 46379,
                "http://127.0.0.1:46333",
                "mongodb://127.0.0.1:46017/?directConnection=true",
                "http://127.0.0.1:46920",
                "http://127.0.0.1:46900",
                "http://127.0.0.1:46800",
                "http://127.0.0.1:46474",
                // The development key of the disposable test stack, as in deploy/compose.yaml.
                "cHJvb2Ytb2YtZGVsZXRpb24tbG9jYWwtZGV2LWtleSE=",
                repository.resolve("deploy/compose.yaml"),
                stores);
    }

    public boolean uses(String store) {
        return stores.contains(store);
    }

    /** Every store a user must be found in before anything is deleted. */
    public List<String> baselineStores() {
        var all = new ArrayList<>(List.of("postgres", "redis", "qdrant", "kafka"));
        all.addAll(stores);
        return all;
    }
}
