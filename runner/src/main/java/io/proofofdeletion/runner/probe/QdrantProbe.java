package io.proofofdeletion.runner.probe;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import io.proofofdeletion.runner.Http;
import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.Redact;
import tools.jackson.databind.JsonNode;

/** Every point in every Qdrant collection. */
public class QdrantProbe implements Probe {

    private final String url;

    public QdrantProbe(String url) {
        this.url = url;
    }

    @Override
    public String store() {
        return "qdrant";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        for (JsonNode collection : Http.expect("GET", url + "/collections", null).json().path("result")
                .path("collections")) {
            scroll(collection.path("name").asString(), markers, found);
        }
        return found;
    }

    private void scroll(String collection, Markers markers, Map<Integer, Set<String>> found) {
        JsonNode offset = null;
        do {
            var request = new HashMap<String, Object>(Map.of("limit", 1000, "with_payload", true));
            if (offset != null) {
                request.put("offset", offset);
            }
            var response = Http.send("POST", url + "/collections/" + collection + "/points/scroll", request,
                    Duration.ofSeconds(30));
            if (!response.ok()) {
                throw new IllegalStateException("Could not read Qdrant: " + response.body());
            }
            JsonNode result = response.json().path("result");
            for (JsonNode point : result.path("points")) {
                String record = collection + " " + point.path("id").asString() + " " + point.path("payload");
                var fields = new TreeSet<String>(point.path("payload").propertyNames());
                String location = "collection " + collection + ", point "
                        + Redact.hash(point.path("id").asString()) + ", fields " + String.join(", ", fields);
                Probe.file(found, markers, record, Probe.record(location, record));
            }
            offset = result.path("next_page_offset");
        } while (offset != null && !offset.isNull() && !offset.isMissingNode());
    }
}
