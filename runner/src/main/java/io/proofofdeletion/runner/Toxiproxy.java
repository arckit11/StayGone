package io.proofofdeletion.runner;

import java.util.Map;

/** Breaks the connections between the app and its stores. The runner's own connections do not pass through it. */
public class Toxiproxy {

    private final String url;
    private final Events events;
    private boolean faulty;

    public Toxiproxy(String url, Events events) {
        this.url = url;
        this.events = events;
    }

    /** Removes every fault. */
    public void reset() {
        Http.expect("POST", url + "/reset", null);
        if (faulty) {
            faulty = false;
            events.emit(Events.FAULT_OFF, null, "all connection faults removed");
        }
    }

    /** Closes the proxy's connections and refuses new ones. */
    public void disable(String proxy) {
        Http.expect("POST", url + "/proxies/" + proxy, Map.of("enabled", false));
        on(proxy, "the connection to " + proxy + " is cut");
    }

    public void enable(String proxy) {
        Http.expect("POST", url + "/proxies/" + proxy, Map.of("enabled", true));
        events.emit(Events.FAULT_OFF, proxy, "the connection to " + proxy + " is restored");
    }

    /** Delays everything coming back from the server. */
    public void slowReplies(String proxy, long millis) {
        toxic(proxy, "latency", Map.of("latency", millis));
        on(proxy, "replies from " + proxy + " are delayed by " + millis / 1000 + "s");
    }

    /** Requests reach the server and take effect; the replies never arrive. */
    public void loseReplies(String proxy) {
        toxic(proxy, "timeout", Map.of("timeout", 0));
        on(proxy, "replies from " + proxy + " are being lost");
    }

    private void on(String proxy, String what) {
        faulty = true;
        events.emit(Events.FAULT_ON, proxy, what);
    }

    private void toxic(String proxy, String type, Map<String, Object> attributes) {
        Http.expect("POST", url + "/proxies/" + proxy + "/toxics",
                Map.of("name", type, "type", type, "stream", "downstream", "attributes", attributes));
    }
}
