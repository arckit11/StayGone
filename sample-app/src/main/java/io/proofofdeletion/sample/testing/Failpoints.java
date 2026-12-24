package io.proofofdeletion.sample.testing;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import io.proofofdeletion.sample.PodProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Lets the runner kill the process right after a chosen workflow step has taken effect and before that is recorded,
 * which is the worst moment. Inert unless {@code pod.test-hooks} is on.
 */
@Component
public class Failpoints {

    private static final Logger log = LoggerFactory.getLogger(Failpoints.class);

    record Armed(String step, UUID subject) {
    }

    private final boolean enabled;
    private final AtomicReference<Armed> armed = new AtomicReference<>();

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
}
