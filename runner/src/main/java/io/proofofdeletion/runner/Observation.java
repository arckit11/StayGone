package io.proofofdeletion.runner;

import java.util.Map;

/**
 * A snapshot, with what the app was saying about each deletion just before it was taken. The order matters: a user
 * reported complete before the stores were read must not be in them.
 */
public record Observation(String when, Map<Integer, String> states, Snapshot snapshot) {
}
