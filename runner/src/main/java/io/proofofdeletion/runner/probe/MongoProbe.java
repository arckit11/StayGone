package io.proofofdeletion.runner.probe;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.mongodb.client.MongoClients;
import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.Redact;

/** Every document in every MongoDB collection outside the server's own databases. */
public class MongoProbe implements Probe {

    private static final List<String> SYSTEM = List.of("admin", "local", "config");

    private final String url;

    public MongoProbe(String url) {
        this.url = url;
    }

    @Override
    public String store() {
        return "mongodb";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        try (var client = MongoClients.create(url)) {
            for (String databaseName : client.listDatabaseNames()) {
                if (SYSTEM.contains(databaseName)) {
                    continue;
                }
                var database = client.getDatabase(databaseName);
                for (String collection : database.listCollectionNames()) {
                    for (var document : database.getCollection(collection).find()) {
                        String content = document.toJson();
                        String location = "collection " + databaseName + "." + collection + ", document "
                                + Redact.hash(String.valueOf(document.get("_id"))) + ", fields "
                                + String.join(", ", document.keySet());
                        Probe.file(found, markers, content, Probe.record(location, content));
                    }
                }
            }
        }
        return found;
    }
}
