package io.proofofdeletion.runner;

import java.nio.file.Path;

/** Where the system under test is. The defaults are the bundled stack in deploy/compose.yaml. */
public record Settings(String appUrl, String indexerUrl, String appDbUrl, String guardDbUrl, String dbUser,
                       String dbPassword, String kafka, String redisHost, int redisPort, String qdrantUrl,
                       String toxiproxyUrl, String masterKey, Path composeFile) {

    public static Settings bundled(Path repository) {
        return new Settings(
                "http://127.0.0.1:46080",
                "http://127.0.0.1:46081",
                "jdbc:postgresql://127.0.0.1:46432/app",
                "jdbc:postgresql://127.0.0.1:46432/guard",
                "pod", "pod",
                "localhost:46092",
                "127.0.0.1", 46379,
                "http://127.0.0.1:46333",
                "http://127.0.0.1:46474",
                // The development key of the disposable test stack, as in deploy/compose.yaml.
                "cHJvb2Ytb2YtZGVsZXRpb24tbG9jYWwtZGV2LWtleSE=",
                repository.resolve("deploy/compose.yaml"));
    }
}
