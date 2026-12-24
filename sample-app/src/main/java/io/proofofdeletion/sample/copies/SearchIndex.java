package io.proofofdeletion.sample.copies;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** Ticket text in Elasticsearch, for full-text search. */
class SearchIndex implements CopyStore {

    private final RestClient http;

    SearchIndex(RestClient http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "elasticsearch";
    }

    @Override
    public void delete(UUID userId) {
        // A search cannot see a document until a refresh, so neither can delete-by-query.
        ignoringNoIndex(() -> http.post().uri("/tickets/_refresh").retrieve().toBodilessEntity());
        ignoringNoIndex(() -> http.post().uri("/tickets/_delete_by_query?refresh=true&conflicts=proceed")
                .contentType(MediaType.APPLICATION_JSON).body(ofUser(userId)).retrieve().toBodilessEntity());
    }

    @Override
    public long count(UUID userId) {
        try {
            http.post().uri("/tickets/_refresh").retrieve().toBodilessEntity();
            return http.post().uri("/tickets/_count").contentType(MediaType.APPLICATION_JSON).body(ofUser(userId))
                    .retrieve().body(JsonNode.class).path("count").asLong();
        } catch (HttpClientErrorException.NotFound e) {
            return 0;
        }
    }

    private static void ignoringNoIndex(Runnable call) {
        try {
            call.run();
        } catch (HttpClientErrorException.NotFound e) {
            // No index, so nothing of anyone's to remove.
        }
    }

    private static Map<String, Object> ofUser(UUID userId) {
        return Map.of("query", Map.of("term", Map.of("user_id", userId.toString())));
    }
}
