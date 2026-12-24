package io.proofofdeletion.server.auth;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Slows password guessing: after ten failures for one address in five minutes, further tries are refused. */
@Component
class LoginLimiter {

    private static final int LIMIT = 10;
    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final int MAX_ADDRESSES = 10_000;

    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();

    void check(String email) {
        var recent = failures.get(email);
        if (recent != null) {
            synchronized (recent) {
                recent.removeIf(at -> at.isBefore(Instant.now().minus(WINDOW)));
                if (recent.size() >= LIMIT) {
                    throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts; try later");
                }
            }
        }
    }

    void failed(String email) {
        if (failures.size() >= MAX_ADDRESSES) {
            failures.clear();
        }
        var recent = failures.computeIfAbsent(email, key -> new ArrayDeque<>());
        synchronized (recent) {
            recent.add(Instant.now());
        }
    }

    void succeeded(String email) {
        failures.remove(email);
    }
}
