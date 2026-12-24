package io.proofofdeletion.sample.search;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.proofofdeletion.sample.PodProperties;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

/** The model service: embeds a question and composes an answer. Composing is the slow part of a real AI search. */
@Component
public class ModelClient {

    private final RestClient http;

    ModelClient(PodProperties properties) {
        http = Http.client(properties.modelUrl(), Duration.ofSeconds(30));
    }

    public List<Double> embed(String text) {
        var vector = new ArrayList<Double>();
        post("/embed", Map.of("text", text)).path("vector").forEach(value -> vector.add(value.asDouble()));
        return vector;
    }

    public List<String> compose(String question, List<String> passages) {
        var answer = new ArrayList<String>();
        post("/compose", Map.of("question", question, "passages", passages)).path("passages")
                .forEach(passage -> answer.add(passage.asString()));
        return answer;
    }

    private JsonNode post(String path, Object body) {
        return http.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body)
                .retrieve().body(JsonNode.class);
    }
}
