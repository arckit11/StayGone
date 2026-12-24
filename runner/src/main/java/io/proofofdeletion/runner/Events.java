package io.proofofdeletion.runner;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * What happens during one run, in order. Messages are built from counts and user numbers, never from data read out
 * of a store, and pass through {@link Redact} in case an error carried some in.
 */
public class Events {

    public static final String PHASE = "PHASE";
    public static final String ACTION = "ACTION";
    public static final String FAULT_ON = "FAULT_ON";
    public static final String FAULT_OFF = "FAULT_OFF";
    public static final String FAULT_FELT = "FAULT_FELT";
    public static final String OBSERVATION = "OBSERVATION";

    public record Event(int seq, String type, String store, String message, Map<String, Object> data, Instant at) {
    }

    /** The run is no longer this runner's to finish. */
    public static class Abandoned extends RuntimeException {
        Abandoned(String why) {
            super(why);
        }
    }

    private final Instant started = Instant.now();
    private final List<Event> all = new ArrayList<>();
    private final Consumer<Event> listener;
    private volatile String abandoned;

    public Events(Consumer<Event> listener) {
        this.listener = listener;
    }

    public static Events unheard() {
        return new Events(event -> { });
    }

    public void emit(String type, String store, String message) {
        emit(type, store, message, null);
    }

    public synchronized void emit(String type, String store, String message, Map<String, Object> data) {
        var event = new Event(all.size() + 1, type, store, Redact.clean(message), data, Instant.now());
        all.add(event);
        listener.accept(event);
    }

    public void abandon(String why) {
        abandoned = why;
    }

    public void checkStillOurs() {
        if (abandoned != null) {
            throw new Abandoned(abandoned);
        }
    }

    public synchronized List<String> history() {
        return all.stream().map(event -> "+%.1fs %s".formatted(
                Duration.between(started, event.at()).toMillis() / 1000.0, event.message())).toList();
    }
}
