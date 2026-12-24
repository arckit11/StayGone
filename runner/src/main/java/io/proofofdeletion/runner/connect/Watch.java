package io.proofofdeletion.runner.connect;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.mongodb.client.MongoClients;
import io.proofofdeletion.runner.Home;
import io.proofofdeletion.runner.Http;
import io.proofofdeletion.runner.ObjectStorage;
import io.proofofdeletion.runner.probe.ChromaProbe;
import org.bson.Document;
import redis.clients.jedis.Jedis;

/**
 * Watch mode: looks for erased users in an app's stores and changes nothing, so it can be pointed at production.
 * The list of who was erased is itself a record about people, so it stays on this machine and entries leave it after
 * the period the config sets. What is reported carries a keyed hash in place of each user.
 */
public class Watch {

    public static final String GONE = "GONE";
    public static final String RETURNED = "RETURNED";
    /** The place could not be read, which is not the same as finding nothing. */
    public static final String UNKNOWN = "UNKNOWN";

    /** What one look found for one user in one store. */
    /** @param added when the user was put on the list, as an ISO time */
    public record Sighting(String subject, String store, String state, String added) {
    }

    private record Entry(Map<String, String> identifiers, String added) {
    }

    private record Watched(String key, List<Entry> entries) {
    }

    private final AppConfig config;
    private final Path file;

    public Watch(Home home, AppConfig config) {
        if (config.watch() == null) {
            throw new IllegalArgumentException(config.file().getFileName() + " has no watch section");
        }
        this.config = config;
        this.file = home.file("watch-" + config.name() + ".json");
    }

    /**
     * @param users each one's identifiers, by name, as the watch section refers to them
     * @return how many are on the list now
     */
    public int add(List<Map<String, String>> users) {
        for (var user : users) {
            for (var find : config.watch().find()) {
                if (user.getOrDefault(find.by(), "").isBlank()) {
                    throw new IllegalArgumentException("Each user needs " + find.by() + "=…, which "
                            + find.place() + " is searched by");
                }
            }
        }
        var watched = load();
        var entries = new ArrayList<>(watched.entries());
        for (var user : users) {
            var identifiers = new TreeMap<>(user);
            entries.removeIf(entry -> entry.identifiers().equals(identifiers));
            entries.add(new Entry(identifiers, Instant.now().toString()));
        }
        save(new Watched(watched.key(), entries));
        return entries.size();
    }

    /** How long a user stays on the list, as the config says it. */
    public String keep() {
        return config.watch().keep() == null ? "30d" : config.watch().keep();
    }

    /** Drops entries past their time, then looks for everyone who is left. */
    public List<Sighting> check() {
        var watched = load();
        var oldest = Instant.now().minus(config.keepFor());
        var current = watched.entries().stream()
                .filter(entry -> Instant.parse(entry.added()).isAfter(oldest)).toList();
        if (current.size() != watched.entries().size()) {
            save(new Watched(watched.key(), current));
        }
        var sightings = new ArrayList<Sighting>();
        for (var entry : current) {
            String subject = hash(watched.key(), entry.identifiers());
            var byStore = new TreeMap<String, String>();
            for (var find : config.watch().find()) {
                String state;
                try {
                    state = holds(find, entry.identifiers().get(find.by())) ? RETURNED : GONE;
                } catch (RuntimeException e) {
                    System.err.println("Could not look in " + find.place() + ": " + e.getMessage());
                    state = UNKNOWN;
                }
                // The worst of what a store's places say: found beats unreadable, which beats gone.
                byStore.merge(find.store(), state, (a, b) -> a.equals(RETURNED) || b.equals(RETURNED) ? RETURNED
                        : a.equals(UNKNOWN) || b.equals(UNKNOWN) ? UNKNOWN : GONE);
            }
            byStore.forEach((store, state) -> sightings.add(new Sighting(subject, store, state, entry.added())));
        }
        return sightings;
    }

    private boolean holds(AppConfig.Find find, String value) {
        var store = config.store(find.store());
        return switch (find.store()) {
            case "postgres" -> inPostgres(store, find, value);
            case "redis" -> {
                var url = URI.create(store.url());
                try (var redis = new Jedis(url)) {
                    yield redis.exists(find.key().replace("{" + find.by() + "}", value));
                }
            }
            case "mongodb" -> {
                int dot = find.collection().indexOf('.');
                try (var mongo = MongoClients.create(store.url())) {
                    var values = new ArrayList<Object>(List.of(value));
                    if (value.matches("-?[0-9]{1,18}")) {
                        values.add(Long.parseLong(value));
                    }
                    yield mongo.getDatabase(find.collection().substring(0, dot))
                            .getCollection(find.collection().substring(dot + 1))
                            .countDocuments(new Document(find.field(), new Document("$in", values))) > 0;
                }
            }
            case "elasticsearch" -> {
                var response = Http.send("POST", store.url() + "/" + find.index() + "/_count",
                        Map.of("query", Map.of("term", Map.of(find.field(), value))), Duration.ofSeconds(10));
                yield answered(response).path("count").asLong() > 0;
            }
            case "s3" -> {
                String prefix = find.prefix().replace("{" + find.by() + "}", value);
                try (var s3 = ObjectStorage.open(store.url(), store.user(), store.password())) {
                    yield s3.versions(find.bucket()).stream().anyMatch(version -> version.key().startsWith(prefix));
                }
            }
            case "qdrant" -> {
                var response = Http.send("POST", store.url() + "/collections/"
                                + URLEncoder.encode(find.collection(), StandardCharsets.UTF_8) + "/points/count",
                        Map.of("exact", true, "filter", Map.of("must",
                                List.of(Map.of("key", find.field(), "match", Map.of("value", value))))),
                        Duration.ofSeconds(10));
                yield answered(response).path("result").path("count").asLong() > 0;
            }
            case "chroma" -> {
                String collections = store.url() + ChromaProbe.COLLECTIONS;
                var collection = answered(Http.send("GET", collections + "/" + find.collection(), null,
                        Duration.ofSeconds(10))).path("id").asString();
                var response = Http.send("POST", collections + "/" + collection + "/get",
                        Map.of("where", Map.of(find.field(), value), "limit", 1, "include", List.of()),
                        Duration.ofSeconds(10));
                yield !answered(response).path("ids").isEmpty();
            }
            default -> throw new IllegalStateException(find.store());
        };
    }

    private static tools.jackson.databind.JsonNode answered(Http.Response response) {
        if (!response.ok()) {
            throw new IllegalStateException("it answered " + response.status());
        }
        return response.json();
    }

    private static boolean inPostgres(AppConfig.Store store, AppConfig.Find find, String value) {
        try (var connection = DriverManager.getConnection(store.url(), store.user(), store.password())) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            // The names were checked against a narrow pattern when the config was loaded.
            try (var statement = connection.prepareStatement("SELECT EXISTS (SELECT 1 FROM " + find.table()
                    + " WHERE " + find.column() + "::text = ?)")) {
                statement.setString(1, value);
                var result = statement.executeQuery();
                result.next();
                return result.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * Keyed, because an app's IDs are often small numbers, and a plain hash of one can be undone by trying them all.
     * The key never leaves this machine.
     */
    private static String hash(String key, Map<String, String> identifiers) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(key), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(new TreeMap<>(identifiers).toString()
                    .getBytes(StandardCharsets.UTF_8)), 0, 12);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Watched load() {
        try {
            if (!Files.exists(file)) {
                var key = new byte[32];
                new SecureRandom().nextBytes(key);
                return new Watched(Base64.getEncoder().encodeToString(key), List.of());
            }
            return Http.JSON.readValue(Files.readString(file), Watched.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Readable by this user only, and replaced in one step so that a crash cannot leave half a list. */
    private void save(Watched watched) {
        try {
            var next = Files.createTempFile(file.getParent(), "watch", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(next, Http.JSON.writeValueAsBytes(watched));
            Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
