package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** JSON over HTTP, for the app's adapter, Qdrant and Toxiproxy. */
public final class Http {

    public static final JsonMapper JSON = JsonMapper.builder().build();

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public record Response(int status, String body) {

        public boolean ok() {
            return status < 300;
        }

        public JsonNode json() {
            return JSON.readTree(body);
        }
    }

    private Http() {
    }

    /** @throws UncheckedIOException if no answer came at all */
    public static Response send(String method, String url, Object body, Duration timeout) {
        var request = HttpRequest.newBuilder(URI.create(url))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build();
        try {
            var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(method + " " + url + ": " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public static Response expect(String method, String url, Object body) {
        var response = send(method, url, body, Duration.ofSeconds(30));
        if (!response.ok()) {
            throw new IllegalStateException(method + " " + url + " answered " + response.status() + ": "
                    + response.body());
        }
        return response;
    }
}
