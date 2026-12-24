package io.proofofdeletion.runner.probe;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import io.proofofdeletion.runner.Http;
import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.Redact;
import tools.jackson.databind.JsonNode;

/** Every document in every Elasticsearch index that is not one of its own. */
public class ElasticsearchProbe implements Probe {

    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final String url;

    public ElasticsearchProbe(String url) {
        this.url = url;
    }

    @Override
    public String store() {
        return "elasticsearch";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        for (JsonNode index : expect("GET", "/_cat/indices?format=json", null)) {
            String name = index.path("index").asString();
            if (!name.startsWith(".")) {
                scroll(name, markers, found);
            }
        }
        return found;
    }

    private void scroll(String index, Markers markers, Map<Integer, Set<String>> found) {
        // Without a refresh a search can still show what has been deleted, or miss what has been written.
        expect("POST", "/" + index + "/_refresh", null);
        JsonNode page = expect("POST", "/" + index + "/_search?scroll=1m", Map.of("size", 1000));
        while (!page.path("hits").path("hits").isEmpty()) {
            for (JsonNode hit : page.path("hits").path("hits")) {
                String content = hit.path("_id").asString() + " " + hit.path("_source");
                String location = "index " + index + ", document " + Redact.hash(hit.path("_id").asString())
                        + ", fields " + String.join(", ", new TreeSet<>(hit.path("_source").propertyNames()));
                Probe.file(found, markers, content, Probe.record(location, content));
            }
            page = expect("POST", "/_search/scroll",
                    Map.of("scroll", "1m", "scroll_id", page.path("_scroll_id").asString()));
        }
    }

    private JsonNode expect(String method, String path, Object body) {
        var response = Http.send(method, url + path, body, LIMIT);
        if (!response.ok()) {
            throw new IllegalStateException("Could not read Elasticsearch: " + response.body());
        }
        return response.json();
    }
}
