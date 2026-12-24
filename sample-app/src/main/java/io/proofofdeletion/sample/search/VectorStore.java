package io.proofofdeletion.sample.search;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** Ticket embeddings in Qdrant. The indexer writes them; the app searches and deletes them. */
@Component
public class VectorStore {

    private static final String COLLECTION = "/collections/tickets/points";

    private final RestClient http;

    VectorStore(PodProperties properties) {
        http = Http.client(properties.qdrantUrl(), Duration.ofSeconds(3));
    }

    public List<String> search(UUID userId, List<Double> vector) {
        JsonNode result = post("/query", Map.of("query", vector, "filter", ofUser(userId), "limit", 5,
                "with_payload", true));
        var passages = new ArrayList<String>();
        result.path("result").path("points")
                .forEach(point -> passages.add(point.path("payload").path("text").asString()));
        return passages;
    }

    public void delete(UUID userId) {
        post("/delete?wait=true", Map.of("filter", ofUser(userId)));
    }

    public long count(UUID userId) {
        return post("/count", Map.of("filter", ofUser(userId), "exact", true)).path("result").path("count").asLong();
    }

    private JsonNode post(String path, Object body) {
        return http.post().uri(COLLECTION + path).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
    }

    private static Map<String, Object> ofUser(UUID userId) {
        return Map.of("must", List.of(Map.of("key", "user_id", "match", Map.of("value", userId.toString()))));
    }
}
