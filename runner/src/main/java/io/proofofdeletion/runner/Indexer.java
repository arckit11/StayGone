package io.proofofdeletion.runner;

import java.util.Map;

/** The sample app's test hooks on its indexer: the clock of its dead letters, and its model migration. */
public class Indexer {

    public record Migration(String state, int read, int written, String error) {
    }

    private final String url;

    public Indexer(String url) {
        this.url = url;
    }

    /** Tries again whatever would be due this many hours from now. @return how many were retried */
    public int retryDeadLetters(int hoursAhead) {
        var response = Http.expect("POST", url + "/dead-letters/retry", Map.of("hoursAhead", hoursAhead)).json();
        return response.path("retried").asInt();
    }

    public void startMigration() {
        Http.expect("POST", url + "/migrate", Map.of());
    }

    public Migration migration() {
        var status = Http.expect("GET", url + "/migrate", null).json();
        return new Migration(status.path("state").asString(), status.path("read").asInt(),
                status.path("written").asInt(), status.path("error").asString(""));
    }
}
