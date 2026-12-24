package io.proofofdeletion.runner.connect;

import java.net.URI;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.mongodb.client.MongoClients;
import io.proofofdeletion.runner.InvalidRun;
import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.probe.ChromaProbe;
import io.proofofdeletion.runner.probe.ElasticsearchProbe;
import io.proofofdeletion.runner.probe.KafkaProbe;
import io.proofofdeletion.runner.probe.MongoProbe;
import io.proofofdeletion.runner.probe.PostgresProbe;
import io.proofofdeletion.runner.probe.Probe;
import io.proofofdeletion.runner.probe.QdrantProbe;
import io.proofofdeletion.runner.probe.RedisProbe;
import io.proofofdeletion.runner.probe.S3Probe;
import io.proofofdeletion.runner.probe.SealedEvents;
import redis.clients.jedis.Jedis;

/** The probes for a connected app's stores, and the check that they are a test environment. */
class ConnectedStores {

    static final String MARKER = "proof_of_deletion_test_environment";

    private ConnectedStores() {
    }

    /** @param ids filled once the users exist: the app's ID for each, to the user's number */
    static List<Probe> probes(AppConfig config, Map<String, Integer> ids) {
        return config.stores().stream().map(store -> switch (store.type()) {
            case "postgres" -> withReferences(PostgresProbe.everything("postgres", store.url(), store.user(),
                    store.password(), SealedEvents.none()), store, ids);
            case "redis" -> new RedisProbe(URI.create(store.url()));
            case "mongodb" -> new MongoProbe(store.url());
            case "elasticsearch" -> new ElasticsearchProbe(store.url());
            case "s3" -> new S3Probe(store.url(), store.user(), store.password());
            case "qdrant" -> new QdrantProbe(store.url());
            case "chroma" -> new ChromaProbe(store.url());
            case "kafka" -> (Probe) new KafkaProbe(store.url(), SealedEvents.none());
            default -> throw new IllegalStateException(store.type());
        }).toList();
    }

    /** Adds rows that point at a user by ID and hold no marker, such as a membership of a list. */
    private static Probe withReferences(Probe rows, AppConfig.Store store, Map<String, Integer> ids) {
        if (store.references() == null || store.references().isEmpty()) {
            return rows;
        }
        return new Probe() {
            @Override
            public String store() {
                return rows.store();
            }

            @Override
            public Map<Integer, Set<String>> read(Markers markers) {
                var found = new ConcurrentHashMap<>(rows.read(markers));
                if (ids.isEmpty()) {
                    return found;
                }
                try (var connection = DriverManager.getConnection(store.url(), store.user(), store.password())) {
                    for (String reference : store.references()) {
                        int dot = reference.lastIndexOf('.');
                        String table = reference.substring(0, dot);
                        String column = reference.substring(dot + 1);
                        // The names were checked against a narrow pattern when the config was loaded.
                        try (var statement = connection.prepareStatement("SELECT t." + column + "::text, t::text FROM "
                                + table + " t WHERE t." + column + "::text = ANY(?)")) {
                            statement.setArray(1, connection.createArrayOf("text", ids.keySet().toArray()));
                            var result = statement.executeQuery();
                            while (result.next()) {
                                found.computeIfAbsent(ids.get(result.getString(1)),
                                                key -> new java.util.TreeSet<>())
                                        .add(Probe.record("table " + table, result.getString(2)));
                            }
                        }
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException("Could not read the references", e);
                }
                return found;
            }
        };
    }

    /**
     * The runner refuses to go further unless the owner has marked the app's stores as a test environment: it
     * creates and deletes users, and a restore scenario overwrites a database. Every PostgreSQL store must carry the
     * marker, and at least one store must.
     */
    static void requireTestEnvironment(AppConfig config) {
        boolean marked = false;
        for (var store : config.stores()) {
            switch (store.type()) {
                case "postgres" -> {
                    if (!hasRow(store)) {
                        throw refusal("the postgres store has no " + MARKER + " table with a row in it");
                    }
                    marked = true;
                }
                case "redis" -> {
                    var url = URI.create(store.url());
                    try (var redis = new Jedis(url)) {
                        marked |= redis.exists(MARKER);
                    }
                }
                case "mongodb" -> {
                    try (var mongo = MongoClients.create(store.url())) {
                        for (String database : mongo.listDatabaseNames()) {
                            for (String collection : mongo.getDatabase(database).listCollectionNames()) {
                                marked |= collection.equals(MARKER);
                            }
                        }
                    }
                }
                default -> {
                }
            }
        }
        if (!marked) {
            throw refusal("no store carries the test-environment marker (see docs/connect.md)");
        }
    }

    private static boolean hasRow(AppConfig.Store store) {
        try (var connection = DriverManager.getConnection(store.url(), store.user(), store.password());
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM " + MARKER + ")")) {
            return result.next() && result.getBoolean(1);
        } catch (SQLException e) {
            if ("42P01".equals(e.getSQLState())) {   // no such table
                return false;
            }
            throw new IllegalStateException("Cannot reach the postgres store: " + e.getMessage(), e);
        }
    }

    private static InvalidRun refusal(String why) {
        return new InvalidRun("Refusing to run: " + why);
    }
}
