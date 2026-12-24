package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.mongodb.client.MongoClients;
import io.proofofdeletion.runner.probe.ChromaProbe;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.bson.Document;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.params.ScanParams;
import tools.jackson.databind.JsonNode;

/**
 * Lists the fields in the stores and asks the mapping assistant which hold personal data. It only reads. Sample
 * values go to the assistant, which runs here with no network, and no further.
 */
public final class DataMap {

    private static final int SAMPLES = 5;
    private static final int LONGEST_SAMPLE = 200;
    private static final Pattern LONG_ID = Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{16,}|\\d{4,}");

    public record Suggestion(String store, String table, String field, String category, String source, double score) {
    }

    /** What the assistant is shown of one field. */
    private static final class Field {

        private final String type;
        private final List<String> samples = new ArrayList<>();

        private Field(String type) {
            this.type = type;
        }
    }

    private record Name(String store, String table, String field) {
    }

    private final Settings settings;
    private final Map<Name, Field> fields = new LinkedHashMap<>();

    public DataMap(Settings settings) {
        this.settings = settings;
    }

    private void add(String store, String table, String field, String type, String sample) {
        // A name can carry a value, such as a document keyed by a user's ID or email address.
        var name = new Name(store, clean(table), clean(field));
        var found = fields.computeIfAbsent(name, ignored -> new Field(type));
        if (sample != null && !sample.isBlank() && found.samples.size() < SAMPLES) {
            found.samples.add(sample.length() > LONGEST_SAMPLE ? sample.substring(0, LONGEST_SAMPLE) : sample);
        }
    }

    private static String clean(String name) {
        return Redact.clean(LONG_ID.matcher(name).replaceAll("{id}"));
    }

    /** @return how many fields were found */
    public int collect() {
        postgres();
        kafka();
        redis();
        qdrant();
        if (settings.uses("mongodb")) {
            mongo();
        }
        if (settings.uses("elasticsearch")) {
            elasticsearch();
        }
        if (settings.uses("s3")) {
            s3();
        }
        if (settings.uses("chroma")) {
            chroma();
        }
        return fields.size();
    }

    private void postgres() {
        try (var connection = DriverManager.getConnection(settings.appDbUrl(), settings.dbUser(),
                settings.dbPassword());
             var statement = connection.createStatement();
             var columns = statement.executeQuery("""
                     SELECT table_name, column_name, data_type FROM information_schema.columns
                      WHERE table_schema = 'public'
                        AND table_name NOT IN ('flyway_schema_history', 'proof_of_deletion_test_environment')
                      ORDER BY table_name, ordinal_position
                     """)) {
            while (columns.next()) {
                column(connection, columns.getString(1), columns.getString(2), columns.getString(3));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read the app's database", e);
        }
    }

    private void column(Connection connection, String table, String column, String type) throws SQLException {
        add("postgres", table, column, type, null);
        String name = quoted(column);
        try (var statement = connection.createStatement();
             var values = statement.executeQuery("SELECT left(" + name + "::text, " + LONGEST_SAMPLE + ") FROM "
                     + quoted(table) + " WHERE " + name + " IS NOT NULL LIMIT " + SAMPLES)) {
            while (values.next()) {
                add("postgres", table, column, type, values.getString(1));
            }
        }
    }

    private static String quoted(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }

    private void kafka() {
        var config = Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, settings.kafka(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.listTopics().getOrDefault(KafkaControl.TOPIC, List.of()).stream()
                    .map(found -> new TopicPartition(found.topic(), found.partition())).toList();
            if (partitions.isEmpty()) {
                return;
            }
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var end = consumer.endOffsets(partitions);
            int read = 0;
            var deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (read < 50 && System.nanoTime() < deadline
                    && partitions.stream().anyMatch(each -> consumer.position(each) < end.get(each))) {
                for (var record : consumer.poll(Duration.ofSeconds(1))) {
                    if (record.value() != null) {
                        json("kafka", KafkaControl.TOPIC, Http.JSON.readTree(record.value()));
                        read++;
                    }
                }
            }
        }
    }

    /** Each property of an object, and of the objects directly inside it. */
    private void json(String store, String table, JsonNode object) {
        for (var property : object.properties()) {
            var value = property.getValue();
            if (value.isObject()) {
                for (var inner : value.properties()) {
                    add(store, table, property.getKey() + "." + inner.getKey(), "json", text(inner.getValue()));
                }
            } else {
                add(store, table, property.getKey(), "json", text(value));
            }
        }
    }

    private static String text(JsonNode value) {
        return value.isNull() ? null : value.isString() ? value.asString() : value.toString();
    }

    private void redis() {
        try (var redis = new Jedis(settings.redisHost(), settings.redisPort())) {
            var all = new ScanParams().count(500);
            String cursor = ScanParams.SCAN_POINTER_START;
            do {
                var page = redis.scan(cursor, all);
                for (String key : page.getResult()) {
                    add("redis", key, "value", redis.type(key), switch (redis.type(key)) {
                        case "string" -> redis.get(key);
                        case "hash" -> redis.hvals(key).stream().findFirst().orElse(null);
                        case "list" -> redis.lindex(key, 0);
                        case "set" -> redis.srandmember(key);
                        default -> null;
                    });
                }
                cursor = page.getCursor();
            } while (!cursor.equals(ScanParams.SCAN_POINTER_START));
        }
    }

    private void qdrant() {
        for (var collection : Http.expect("GET", settings.qdrantUrl() + "/collections", null).json().path("result")
                .path("collections")) {
            String name = collection.path("name").asString();
            var points = Http.expect("POST", settings.qdrantUrl() + "/collections/" + name + "/points/scroll",
                    Map.of("limit", SAMPLES, "with_payload", true)).json().path("result").path("points");
            for (var point : points) {
                json("qdrant", name, point.path("payload"));
            }
        }
    }

    private void mongo() {
        try (var mongo = MongoClients.create(settings.mongoUrl())) {
            var database = mongo.getDatabase("support");
            for (String name : database.listCollectionNames()) {
                for (Document document : database.getCollection(name).find().limit(20)) {
                    json("mongodb", name, Http.JSON.readTree(document.toJson()));
                }
            }
        }
    }

    private void elasticsearch() {
        var response = Http.send("POST", settings.elasticsearchUrl() + "/tickets/_search",
                Map.of("size", 20), Duration.ofSeconds(30));
        if (response.status() == 404) {
            return;
        }
        for (var hit : response.json().path("hits").path("hits")) {
            json("elasticsearch", "tickets", hit.path("_source"));
        }
    }

    private void s3() {
        try (var s3 = ObjectStorage.open(settings.s3Url())) {
            for (String bucket : s3.buckets()) {
                for (var version : s3.versions(bucket).stream().limit(SAMPLES).toList()) {
                    add("s3", bucket, "object key", "text", version.key());
                    s3.read(version).ifPresent(bytes -> add("s3", bucket, "object content", "text",
                            new String(bytes, StandardCharsets.UTF_8)));
                }
            }
        }
    }

    private void chroma() {
        String collections = settings.chromaUrl() + ChromaProbe.COLLECTIONS;
        var found = Http.send("GET", collections + "/tickets", null, Duration.ofSeconds(30));
        if (!found.ok()) {
            return;
        }
        var page = Http.expect("POST", collections + "/" + found.json().path("id").asString() + "/get",
                Map.of("limit", SAMPLES, "include", List.of("documents", "metadatas"))).json();
        for (var document : page.path("documents")) {
            add("chroma", "tickets", "document", "text", text(document));
        }
        for (var metadata : page.path("metadatas")) {
            json("chroma", "tickets", metadata);
        }
    }

    /** Runs the assistant over what was collected, in a container that has no network. */
    public List<Suggestion> suggest(boolean useModel) {
        var request = new ArrayList<Map<String, Object>>();
        fields.forEach((name, field) -> request.add(Map.of("store", name.store(), "table", name.table(),
                "field", name.field(), "type", field.type, "samples", field.samples)));
        var assistant = settings.composeFile().getParent().resolveSibling("assistant");
        try {
            var input = Files.createTempFile("pod-fields", ".json");   // readable by this user only
            var errors = Files.createTempFile("pod-assistant", ".log");
            try {
                Files.write(input, Http.JSON.writeValueAsBytes(Map.of("fields", request, "useModel", useModel)));
                var process = new ProcessBuilder("docker", "run", "--rm", "-i", "--network", "none", "--memory", "1g",
                        "-e", "PYTHONDONTWRITEBYTECODE=1", "-v", assistant + ":/srv/assistant:ro", "pod-indexer",
                        "python", "/srv/assistant/main.py")
                        .redirectInput(input.toFile()).redirectError(errors.toFile()).start();
                var output = process.getInputStream().readAllBytes();
                if (process.waitFor() != 0) {
                    throw new IllegalStateException("The mapping assistant failed: " + Files.readString(errors));
                }
                var suggestions = new ArrayList<Suggestion>();
                for (var each : Http.JSON.readTree(output).path("suggestions")) {
                    suggestions.add(new Suggestion(each.path("store").asString(), each.path("table").asString(),
                            each.path("field").asString(), each.path("category").asString(),
                            each.path("source").asString(), each.path("score").asDouble()));
                }
                return suggestions;
            } finally {
                Files.delete(input);
                Files.delete(errors);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
