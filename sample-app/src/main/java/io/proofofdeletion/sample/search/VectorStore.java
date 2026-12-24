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

/**
 * Ticket embeddings in Qdrant. The indexer writes them; the app searches and deletes them. A deletion covers every
 * copy of the collection, including one that a model migration is filling.
 */
@Component
public class VectorStore {

    private static final String PREFIX = "tickets";

    private final RestClient http;

    VectorStore(PodProperties properties) {
        http = Http.client(properties.qdrantUrl(), Duration.ofSeconds(3));
    }

    public List<String> search(UUID userId, List<Double> vector) {
        JsonNode result = post(PREFIX, "/query", Map.of("query", vector, "filter", ofUser(userId), "limit", 5,
                "with_payload", true));
        var passages = new ArrayList<String>();
        result.path("result").path("points")
                .forEach(point -> passages.add(point.path("payload").path("text").asString()));
        return passages;
    }

    /** The nearest passages from any user's tickets, each with whose it is. */
    public List<Passage> searchAll(List<Double> vector) {
        var passages = new ArrayList<Passage>();
        post(PREFIX, "/query", Map.of("query", vector, "limit", 5, "with_payload", true))
                .path("result").path("points").forEach(point -> passages.add(new Passage(
                        UUID.fromString(point.path("payload").path("user_id").asString()),
                        point.path("payload").path("text").asString())));
        return passages;
    }

    public record Passage(UUID userId, String text) {
    }

    public void delete(UUID userId) {
        for (String collection : collections()) {
            post(collection, "/delete?wait=true", Map.of("filter", ofUser(userId)));
        }
    }

    private List<String> collections() {
        var names = new ArrayList<String>();
        http.get().uri("/collections").retrieve().body(JsonNode.class).path("result").path("collections")
                .forEach(collection -> names.add(collection.path("name").asString()));
        return names.stream().filter(name -> name.startsWith(PREFIX)).toList();
    }

    public long count(UUID userId) {
        return collections().stream()
                .mapToLong(collection -> post(collection, "/count", Map.of("filter", ofUser(userId), "exact", true))
                        .path("result").path("count").asLong())
                .sum();
    }

    private JsonNode post(String collection, String path, Object body) {
        return http.post().uri("/collections/" + collection + "/points" + path).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
    }

    private static Map<String, Object> ofUser(UUID userId) {
        return Map.of("must", List.of(Map.of("key", "user_id", "match", Map.of("value", userId.toString()))));
    }
}
