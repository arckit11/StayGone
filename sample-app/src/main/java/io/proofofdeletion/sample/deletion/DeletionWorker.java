package io.proofofdeletion.sample.deletion;

import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.LegalHolds;
import io.proofofdeletion.sample.testing.Failpoints;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Advances saved deletions, one step after another, retrying what fails. */
@Component
class DeletionWorker {

    private static final Logger log = LoggerFactory.getLogger(DeletionWorker.class);
    private static final int PARALLEL = 8;

    private final DeletionRequests requests;
    private final DeletionSteps steps;
    private final Failpoints failpoints;
    private final PodProperties properties;
    private final LegalHolds holds;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots = new Semaphore(PARALLEL);

    DeletionWorker(DeletionRequests requests, DeletionSteps steps, Failpoints failpoints, PodProperties properties,
                   LegalHolds holds) {
        this.holds = holds;
        this.requests = requests;
        this.steps = steps;
        this.failpoints = failpoints;
        this.properties = properties;
    }

    @Scheduled(fixedDelay = 100)
    void poll() {
        if (properties.mode() == PodProperties.Mode.NORMAL || slots.availablePermits() == 0) {
            return;
        }
        for (var claim : requests.claim(slots.availablePermits())) {
            slots.acquireUninterruptibly();
            executor.submit(() -> {
                try {
                    advance(claim);
                } catch (RuntimeException e) {
                    log.warn("Deletion {} could not be saved and will be taken up again: {}", claim.id(), e.toString());
                } finally {
                    slots.release();
                }
            });
        }
    }

    private void advance(DeletionRequests.Claim claim) {
        var done = requests.doneSteps(claim);
        // Retrying mode looks for a hold before it starts. Guarded mode looks again before every step.
        if (done.isEmpty() && holds.isHeld(claim.subject())) {
            requests.finish(claim, "HELD");
            return;
        }
        for (Step step : steps.steps()) {
            if (done.contains(step.name())) {
                continue;
            }
            if (failpoints.isPausedHalfway(claim.subject())) {
                requests.retryLater(claim, Duration.ofMillis(300));
                return;
            }
            if (properties.uses("hold-recheck") && holds.isHeld(claim.subject())) {
                requests.finish(claim, "HELD");
                return;
            }
            Step.Outcome outcome;
            try {
                outcome = step.action().apply(claim.subject());
            } catch (RuntimeException e) {
                requests.stepFailed(claim, step.name(), e.toString());
                return;
            }
            switch (outcome) {
                case NOT_YET -> {
                    requests.retryLater(claim, Duration.ofMillis(500));
                    return;
                }
                case HELD -> {
                    requests.finish(claim, "HELD");
                    return;
                }
                case DONE -> {
                    failpoints.hit(step.name(), claim.subject());
                    if (!requests.stepDone(claim, step.name())) {
                        return;
                    }
                    if (step.name().equals(steps.firstRemoval())) {
                        failpoints.reachedHalfway(claim.subject());
                    }
                }
            }
        }
        requests.finish(claim, "COMPLETE");
    }

    @PreDestroy
    void close() {
        executor.close();
    }
}
