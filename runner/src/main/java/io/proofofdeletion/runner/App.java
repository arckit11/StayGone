package io.proofofdeletion.runner;

import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The app under test, seen only over HTTP. Creating a user (with their data), deleting one and asking for the
 * deletion status are the adapter any tested system provides; the test hooks belong to the bundled sample app.
 */
public class App {

    /** What the app says about a deletion. {@code NONE} means it has no record of one. */
    public static final String COMPLETE = "COMPLETE";
    public static final String UNREACHABLE = "UNREACHABLE";

    private final String url;

    public App(String url) {
        this.url = url;
    }

    public static boolean isTerminal(String state) {
        return state.equals(COMPLETE) || state.equals("NEEDS_ATTENTION") || state.equals("HELD");
    }

    public String createUser(String name, String email, String phone) {
        return Http.expect("POST", url + "/api/users", Map.of("name", name, "email", email, "phone", phone))
                .json().path("id").asString();
    }

    public void createTicket(String userId, String subject, String body) {
        Http.expect("POST", url + "/api/users/" + userId + "/tickets", Map.of("subject", subject, "body", body));
    }

    public record Answer(List<String> passages, boolean cached) {
    }

    public Answer search(String userId, String question) {
        var response = Http.send("GET", url + "/api/users/" + userId + "/search?q="
                + URLEncoder.encode(question, StandardCharsets.UTF_8), null, Duration.ofSeconds(60));
        if (!response.ok()) {
            throw new IllegalStateException("Search answered " + response.status() + ": " + response.body());
        }
        var passages = new ArrayList<String>();
        response.json().path("passages").forEach(passage -> passages.add(passage.asString()));
        return new Answer(passages, response.json().path("cached").asBoolean());
    }

    /** Asks for a deletion. A failure or a lost connection is not an error here: the status will tell. */
    public String delete(String userId) {
        try {
            var response = Http.send("DELETE", url + "/api/users/" + userId, null, Duration.ofSeconds(30));
            return "HTTP " + response.status();
        } catch (UncheckedIOException e) {
            return "no answer";
        }
    }

    public String deletionState(String userId) {
        try {
            var response = Http.send("GET", url + "/api/users/" + userId + "/deletion", null, Duration.ofSeconds(10));
            return response.ok() ? response.json().path("state").asString() : UNREACHABLE;
        } catch (UncheckedIOException e) {
            return UNREACHABLE;
        }
    }

    /** A support-desk search, across every user's tickets. */
    public Answer searchAll(String question, boolean useCache) {
        var response = Http.send("GET", url + "/api/search?cache=" + useCache + "&q="
                + URLEncoder.encode(question, StandardCharsets.UTF_8), null, Duration.ofSeconds(60));
        if (!response.ok()) {
            throw new IllegalStateException("Search answered " + response.status() + ": " + response.body());
        }
        var passages = new ArrayList<String>();
        response.json().path("passages").forEach(passage -> passages.add(passage.asString()));
        return new Answer(passages, response.json().path("cached").asBoolean());
    }

    public void hold(String userId, String reason) {
        Http.expect("POST", url + "/api/users/" + userId + "/hold", Map.of("reason", reason));
    }

    public void pauseHalfway(List<String> userIds) {
        Http.expect("POST", url + "/test/pause-halfway", Map.of("userIds", userIds));
    }

    /** How many deletions have reached the halfway point and are waiting there. */
    public int pausedCount() {
        return Http.expect("GET", url + "/test/paused", null).json().size();
    }

    public void release() {
        Http.expect("POST", url + "/test/release", Map.of());
    }

    public List<String> testSteps() {
        var steps = new ArrayList<String>();
        Http.expect("GET", url + "/test/steps", null).json().forEach(step -> steps.add(step.asString()));
        return steps;
    }

    public void crashAfter(String step, String userId) {
        Http.expect("POST", url + "/test/crash-after", Map.of("step", step, "userId", userId));
    }
}
