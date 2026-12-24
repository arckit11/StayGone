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

/**
 * Slows down guessing. Failed logins are counted by the account tried, against guessing one password, and by the
 * caller's address, against trying one password on many accounts. New accounts are counted by address too. The
 * counts are held in memory: each server counts for itself, and a restart clears them.
 */
@Component
class LoginLimiter {

    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final int BY_ACCOUNT = 10;
    private static final int BY_ADDRESS = 50;
    private static final int SIGNUPS_BY_ADDRESS = 30;
    private static final int MAX_KEYS = 10_000;

    private final Map<String, Deque<Instant>> counted = new ConcurrentHashMap<>();

    void check(String email, String address) {
        refuseOver("account " + email, BY_ACCOUNT);
        refuseOver("address " + address, BY_ADDRESS);
    }

    void failed(String email, String address) {
        count("account " + email);
        count("address " + address);
    }

    /** The address's count stays: one right password does not clear a run of wrong ones on other accounts. */
    void succeeded(String email) {
        counted.remove("account " + email);
    }

    void signup(String address) {
        refuseOver("signup " + address, SIGNUPS_BY_ADDRESS);
        count("signup " + address);
    }

    private void refuseOver(String key, int limit) {
        var recent = counted.get(key);
        if (recent != null) {
            synchronized (recent) {
                recent.removeIf(at -> at.isBefore(Instant.now().minus(WINDOW)));
                if (recent.size() >= limit) {
                    throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Too many attempts; try later");
                }
            }
        }
    }

    private void count(String key) {
        if (counted.size() >= MAX_KEYS) {
            var before = Instant.now().minus(WINDOW);
            counted.values().removeIf(recent -> {
                synchronized (recent) {
                    return recent.isEmpty() || recent.getLast().isBefore(before);
                }
            });
            if (counted.size() >= MAX_KEYS) {
                counted.clear();   // memory matters more than the count
            }
        }
        var recent = counted.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (recent) {
            recent.add(Instant.now());
        }
    }
}
