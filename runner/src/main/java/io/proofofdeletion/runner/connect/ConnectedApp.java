package io.proofofdeletion.runner.connect;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.proofofdeletion.runner.Http;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

/** An app, reached through the calls its config file describes. */
class ConnectedApp {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(id|marker:[A-Za-z0-9_-]+)}");

    private final AppConfig.App app;

    ConnectedApp(AppConfig.App app) {
        this.app = app;
    }

    boolean healthy() {
        return send("GET", app.health() == null ? "/" : app.health(), null).status() < 500;
    }

    /**
     * Makes the call, with {id} and {marker:field} filled in.
     *
     * @return the reply, or status 0 if there was none
     */
    Http.Response call(AppConfig.Call call, String userId, UnaryOperator<String> marker) {
        var body = call.body() == null ? null : fill(call.body(), userId, marker);
        return send(call.method(), fill(call.path(), userId == null ? null : encode(userId), marker), body);
    }

    Http.Response status(String userId) {
        var status = app.status();
        return send(status.method() == null ? "GET" : status.method(),
                fill(status.path(), encode(userId), field -> ""), null);
    }

    private static String encode(String id) {
        return URLEncoder.encode(id, StandardCharsets.UTF_8);
    }

    private static String fill(String text, String id, UnaryOperator<String> marker) {
        return PLACEHOLDER.matcher(text).replaceAll(match -> {
            String value = match.group(1).equals("id") ? id
                    : marker.apply(match.group(1).substring("marker:".length()));
            if (value == null) {
                throw new IllegalArgumentException("{id} is used before there is an ID, in " + text);
            }
            return Matcher.quoteReplacement(value);
        });
    }

    private static JsonNode fill(JsonNode node, String id, UnaryOperator<String> marker) {
        if (node.isString()) {
            return StringNode.valueOf(fill(node.asString(), id, marker));
        }
        if (node instanceof ObjectNode object) {
            var copy = object.objectNode();
            object.properties().forEach(entry -> copy.set(entry.getKey(), fill(entry.getValue(), id, marker)));
            return copy;
        }
        if (node instanceof ArrayNode array) {
            var copy = array.arrayNode();
            array.forEach(item -> copy.add(fill(item, id, marker)));
            return copy;
        }
        return node;
    }

    private Http.Response send(String method, String path, JsonNode body) {
        var request = HttpRequest.newBuilder(URI.create(app.url().replaceAll("/+$", "") + path))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(Http.JSON.writeValueAsString(body)));
        var auth = app.auth();
        if (auth != null && auth.bearer() != null) {
            request.header("Authorization", "Bearer " + auth.bearer());
        } else if (auth != null && auth.user() != null) {
            request.header("Authorization", "Basic " + Base64.getEncoder()
                    .encodeToString((auth.user() + ":" + auth.password()).getBytes(StandardCharsets.UTF_8)));
        }
        if (app.headers() != null) {
            app.headers().forEach(request::header);
        }
        try {
            var response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Http.Response(response.statusCode(), response.body());
        } catch (IOException e) {
            return new Http.Response(0, new UncheckedIOException(e).getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
