package io.proofofdeletion.sample.testing;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import io.proofofdeletion.sample.PodProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Lets the runner act at an exact point inside a deletion: kill the process right after a chosen step has taken
 * effect and before that is recorded, which is the worst moment, or hold deletions halfway while something happens.
 * Inert unless {@code pod.test-hooks} is on.
 */
@Component
public class Failpoints {

    private static final Logger log = LoggerFactory.getLogger(Failpoints.class);

    record Armed(String step, UUID subject) {
    }

    private final boolean enabled;
    private final AtomicReference<Armed> armed = new AtomicReference<>();
    private final Set<UUID> toPause = ConcurrentHashMap.newKeySet();
    private final Set<UUID> paused = ConcurrentHashMap.newKeySet();
    private volatile CountDownLatch release = new CountDownLatch(1);

    Failpoints(PodProperties properties) {
        enabled = properties.testHooks();
    }

    void arm(String step, UUID subject) {
        armed.set(new Armed(step, subject));
    }

    public void hit(String step, UUID subject) {
        if (enabled && Objects.equals(armed.get(), new Armed(step, subject))) {
            log.warn("Failpoint: halting after step {}", step);
            Runtime.getRuntime().halt(137);
        }
    }

    void pauseHalfway(Set<UUID> subjects) {
        release = new CountDownLatch(1);
        paused.clear();
        toPause.addAll(subjects);
    }

    Set<UUID> paused() {
        return paused;
    }

    void release() {
        toPause.clear();
        paused.clear();
        release.countDown();
    }

    /** For a saved workflow: marks the point as reached, so that the worker puts the request down. */
    public void reachedHalfway(UUID subject) {
        if (enabled && toPause.contains(subject)) {
            paused.add(subject);
        }
    }

    public boolean isPausedHalfway(UUID subject) {
        return paused.contains(subject);
    }

    /** For a deletion done within one request: that request waits here. */
    public void waitIfPausedHalfway(UUID subject) {
        var waitFor = release;
        reachedHalfway(subject);
        if (paused.contains(subject)) {
            try {
                if (!waitFor.await(60, TimeUnit.SECONDS)) {
                    log.warn("Nobody released the paused deletion of {}", subject);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
