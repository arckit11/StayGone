package io.proofofdeletion.runner;

import java.util.Map;

/** Breaks the connections between the app and its stores. The runner's own connections do not pass through it. */
public class Toxiproxy {

    private final String url;

    public Toxiproxy(String url) {
        this.url = url;
    }

    /** Removes every fault. */
    public void reset() {
        Http.expect("POST", url + "/reset", null);
    }

    /** Closes the proxy's connections and refuses new ones. */
    public void disable(String proxy) {
        Http.expect("POST", url + "/proxies/" + proxy, Map.of("enabled", false));
    }

    public void enable(String proxy) {
        Http.expect("POST", url + "/proxies/" + proxy, Map.of("enabled", true));
    }

    /** Delays everything coming back from the server. */
    public void slowReplies(String proxy, long millis) {
        toxic(proxy, "latency", Map.of("latency", millis));
    }

    /** Requests reach the server and take effect; the replies never arrive. */
    public void loseReplies(String proxy) {
        toxic(proxy, "timeout", Map.of("timeout", 0));
    }

    private void toxic(String proxy, String type, Map<String, Object> attributes) {
        Http.expect("POST", url + "/proxies/" + proxy + "/toxics",
                Map.of("name", type, "type", type, "stream", "downstream", "attributes", attributes));
    }
}
