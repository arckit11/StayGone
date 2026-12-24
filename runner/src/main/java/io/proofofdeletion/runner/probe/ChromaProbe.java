package io.proofofdeletion.runner.probe;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.Http;
import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.Redact;
import tools.jackson.databind.JsonNode;

/** Every record in every Chroma collection: its document and its metadata. */
public class ChromaProbe implements Probe {

    public static final String COLLECTIONS = "/api/v2/tenants/default_tenant/databases/default_database/collections";
    private static final int PAGE = 500;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final String url;

    public ChromaProbe(String url) {
        this.url = url;
    }

    @Override
    public String store() {
        return "chroma";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        for (JsonNode collection : expect("GET", COLLECTIONS, null)) {
            String name = collection.path("name").asString();
            String get = COLLECTIONS + "/" + collection.path("id").asString() + "/get";
            for (int offset = 0; ; offset += PAGE) {
                JsonNode page = expect("POST", get, Map.of("limit", PAGE, "offset", offset,
                        "include", List.of("documents", "metadatas")));
                for (int i = 0; i < page.path("ids").size(); i++) {
                    String id = page.path("ids").path(i).asString();
                    String content = id + " " + page.path("documents").path(i) + " " + page.path("metadatas").path(i);
                    String location = "collection " + name + ", record " + Redact.hash(id);
                    Probe.file(found, markers, content, Probe.record(location, content));
                }
                if (page.path("ids").size() < PAGE) {
                    break;
                }
            }
        }
        return found;
    }

    private JsonNode expect(String method, String path, Object body) {
        var response = Http.send(method, url + path, body, LIMIT);
        if (!response.ok()) {
            throw new IllegalStateException("Could not read Chroma: " + response.body());
        }
        return response.json();
    }
}
