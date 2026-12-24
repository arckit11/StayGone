package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;

import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import redis.clients.jedis.Jedis;

/** The containers of the bundled test stack, and wiping them between runs. */
public class Stack {

    private static final String TEST_MARKER = "proof_of_deletion_test_environment";

    private final Settings settings;
    private final KafkaControl kafka;

    public Stack(Settings settings, KafkaControl kafka) {
        this.settings = settings;
        this.kafka = kafka;
    }

    public void startStores() {
        compose(Map.of(), "up", "-d", "--wait", "postgres", "kafka", "redis", "qdrant", "toxiproxy");
        Await.until("Qdrant to be ready", Duration.ofSeconds(60),
                () -> Http.send("GET", settings.qdrantUrl() + "/readyz", null, Duration.ofSeconds(2)).ok());
        Await.until("Toxiproxy to be ready", Duration.ofSeconds(30),
                () -> Http.send("GET", settings.toxiproxyUrl() + "/version", null, Duration.ofSeconds(2)).ok());
    }

    /**
     * Refuses to go further unless the owner has marked the target as a test environment. Everything destructive
     * the runner does comes after this.
     */
    public void requireTestEnvironment() {
        try (var connection = DriverManager.getConnection(settings.appDbUrl(), settings.dbUser(),
                settings.dbPassword());
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM " + TEST_MARKER)) {
            result.next();
            if (result.getInt(1) == 0) {
                throw new IllegalStateException("Refusing to run: " + TEST_MARKER + " is empty");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Refusing to run: the target has no test-environment marker ("
                    + e.getMessage() + ")", e);
        }
    }

    /** Empties every store and starts the app and indexer afresh in the given mode. */
    public void reset(String mode, String disabledGuards) {
        requireTestEnvironment();
        compose(Map.of(), "stop", "app", "indexer");
        truncate(settings.appDbUrl());
        truncate(settings.guardDbUrl());
        try (var redis = new Jedis(settings.redisHost(), settings.redisPort())) {
            redis.flushAll();
        }
        Http.send("DELETE", settings.qdrantUrl() + "/collections/tickets", null, Duration.ofSeconds(30));
        deleteTopicAndGroup();

        var environment = Map.of("DELETION_MODE", mode, "DISABLED_GUARDS", disabledGuards);
        // The app first: it creates the topic the indexer subscribes to.
        compose(environment, "up", "-d", "--no-deps", "app");
        awaitApp();
        compose(environment, "up", "-d", "--no-deps", "indexer");
        awaitIndexer();
    }

    public void awaitApp() {
        Await.until("the app to be healthy", Duration.ofSeconds(90), () -> Http
                .send("GET", settings.appUrl() + "/actuator/health", null, Duration.ofSeconds(5)).ok());
    }

    public void awaitIndexer() {
        Await.until("the indexer to be healthy", Duration.ofSeconds(60), () -> Http
                .send("GET", settings.indexerUrl() + "/health", null, Duration.ofSeconds(5)).ok());
    }

    public void pause(String service) {
        compose(Map.of(), "pause", service);
    }

    /** Harmless if the service is not paused. */
    public void unpause(String service) {
        if (!compose(Map.of(), "ps", "-q", "--status", "paused", service).isBlank()) {
            compose(Map.of(), "unpause", service);
        }
    }

    public void stop(String service) {
        compose(Map.of(), "stop", service);
    }

    public void start(String service) {
        compose(Map.of(), "start", service);
    }

    public boolean isRunning(String service) {
        return !compose(Map.of(), "ps", "-q", "--status", "running", service).isBlank();
    }

    /** A backup of the app's database, as it would be taken before a deletion request arrives. */
    public void backup(Path file) {
        String dump = compose(Map.of(), "exec", "-T", "postgres", "pg_dump", "-U", settings.dbUser(), "app");
        try {
            Files.writeString(file, dump);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void truncate(String url) {
        try (var connection = DriverManager.getConnection(url, settings.dbUser(), settings.dbPassword());
             var statement = connection.createStatement()) {
            var tables = new ArrayList<String>();
            try (var result = statement.executeQuery("""
                    SELECT tablename FROM pg_tables WHERE schemaname = 'public'
                       AND tablename NOT IN ('flyway_schema_history', '%s')
                    """.formatted(TEST_MARKER))) {
                while (result.next()) {
                    tables.add('"' + result.getString(1) + '"');
                }
            }
            if (!tables.isEmpty()) {
                statement.execute("TRUNCATE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not empty " + url, e);
        }
    }

    private void deleteTopicAndGroup() {
        ignoring(UnknownTopicOrPartitionException.class,
                () -> kafka.admin().deleteTopics(List.of(KafkaControl.TOPIC)).all().get());
        Await.until("the old consumer group to go", Duration.ofSeconds(60), () -> {
            ignoring(GroupIdNotFoundException.class,
                    () -> kafka.admin().deleteConsumerGroups(List.of(KafkaControl.GROUP)).all().get());
            return true;
        });
        Await.until("the old topic to go", Duration.ofSeconds(30),
                () -> !kafka.admin().listTopics().names().get().contains(KafkaControl.TOPIC));
    }

    private interface KafkaCall {
        void run() throws ExecutionException, InterruptedException;
    }

    private static void ignoring(Class<? extends Exception> expected, KafkaCall call) {
        try {
            call.run();
        } catch (ExecutionException e) {
            if (!expected.isInstance(e.getCause())) {
                throw new IllegalStateException(e.getCause());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private String compose(Map<String, String> environment, String... arguments) {
        var command = new ArrayList<>(List.of("docker", "compose", "-f", settings.composeFile().toString()));
        command.addAll(Arrays.asList(arguments));
        try {
            var builder = new ProcessBuilder(command);
            builder.environment().putAll(environment);
            var errors = Files.createTempFile("pod-compose", ".log");
            builder.redirectError(errors.toFile());
            try {
                var process = builder.start();
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                if (process.waitFor() != 0) {
                    throw new IllegalStateException(String.join(" ", command) + " failed: " + Files.readString(errors));
                }
                return output;
            } finally {
                Files.deleteIfExists(errors);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
