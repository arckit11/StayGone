package io.proofofdeletion.sample.copies;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** Embeddings in Chroma, through its HTTP API. */
class ChromaStore implements CopyStore {

    private static final String COLLECTIONS = "/api/v2/tenants/default_tenant/databases/default_database/collections";

    private final RestClient http;

    ChromaStore(RestClient http) {
        this.http = http;
    }

    @Override
    public String name() {
        return "chroma";
    }

    @Override
    public void delete(UUID userId) {
        String collection = collection();
        if (collection != null) {
            post(collection + "/delete", Map.of("where", Map.of("user_id", userId.toString())));
        }
    }

    @Override
    public long count(UUID userId) {
        String collection = collection();
        return collection == null ? 0 : post(collection + "/get",
                Map.of("where", Map.of("user_id", userId.toString()), "include", List.of())).path("ids").size();
    }

    /** The collection is addressed by an ID that changes if it is made again, so it is looked up each time. */
    private String collection() {
        try {
            return http.get().uri(COLLECTIONS + "/tickets").retrieve().body(JsonNode.class).path("id").asString();
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
    }

    private JsonNode post(String path, Object body) {
        return http.post().uri(COLLECTIONS + "/" + path).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
    }
}
