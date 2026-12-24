package io.proofofdeletion.sample.search;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/**
 * Ticket embeddings in Qdrant. The indexer writes them; the app searches and deletes them. A deletion covers every
 * copy of the collection, including one that a model migration is filling.
 */
@Component
public class VectorStore {

    private static final String LIVE = "tickets";

    /**
     * The live collection, and the one a model migration fills. Named here, and not asked for, so that a delete is
     * sent in one request: one that needs an answer first could never be applied with its reply lost.
     */
    private static final List<String> COLLECTIONS = List.of(LIVE, "tickets_v2");

    private final RestClient http;

    VectorStore(PodProperties properties) {
        http = Http.client(properties.qdrantUrl(), Duration.ofSeconds(3));
    }

    public List<String> search(UUID userId, List<Double> vector) {
        JsonNode result = post(LIVE, "/query", Map.of("query", vector, "filter", ofUser(userId), "limit", 5,
                "with_payload", true));
        var passages = new ArrayList<String>();
        result.path("result").path("points")
                .forEach(point -> passages.add(point.path("payload").path("text").asString()));
        return passages;
    }

    /** The nearest passages from any user's tickets, each with whose it is. */
    public List<Passage> searchAll(List<Double> vector) {
        var passages = new ArrayList<Passage>();
        post(LIVE, "/query", Map.of("query", vector, "limit", 5, "with_payload", true))
                .path("result").path("points").forEach(point -> passages.add(new Passage(
                        UUID.fromString(point.path("payload").path("user_id").asString()),
                        point.path("payload").path("text").asString())));
        return passages;
    }

    public record Passage(UUID userId, String text) {
    }

    public void delete(UUID userId) {
        for (String collection : COLLECTIONS) {
            try {
                post(collection, "/delete?wait=true", Map.of("filter", ofUser(userId)));
            } catch (HttpClientErrorException.NotFound e) {
                // No such collection, so nothing of anyone's to remove.
            }
        }
    }

    public long count(UUID userId) {
        long points = 0;
        for (String collection : COLLECTIONS) {
            try {
                points += post(collection, "/count", Map.of("filter", ofUser(userId), "exact", true))
                        .path("result").path("count").asLong();
            } catch (HttpClientErrorException.NotFound e) {
                // As above.
            }
        }
        return points;
    }

    private JsonNode post(String collection, String path, Object body) {
        return http.post().uri("/collections/" + collection + "/points" + path)
                .contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
    }

    private static Map<String, Object> ofUser(UUID userId) {
        return Map.of("must", List.of(Map.of("key", "user_id", "match", Map.of("value", userId.toString()))));
    }
}
