package io.proofofdeletion.sample.deletion;

import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.LegalHolds;
import io.proofofdeletion.sample.testing.Failpoints;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Two of the adapter's three calls, delete a user and get the deletion status, and placing a legal hold. */
@RestController
@RequestMapping("/api/users/{userId}")
class DeletionController {

    private final DeletionRequests requests;
    private final DeletionSteps steps;
    private final Failpoints failpoints;
    private final PodProperties properties;
    private final LegalHolds holds;

    DeletionController(DeletionRequests requests, DeletionSteps steps, Failpoints failpoints,
                       PodProperties properties, LegalHolds holds) {
        this.holds = holds;
        this.requests = requests;
        this.steps = steps;
        this.failpoints = failpoints;
        this.properties = properties;
    }

    @DeleteMapping
    ResponseEntity<DeletionRequests.Status> delete(@PathVariable UUID userId) {
        if (properties.mode() != PodProperties.Mode.NORMAL) {
            requests.open(userId);
            return ResponseEntity.accepted().body(current(userId));
        }
        // Normal mode: each delete once, in the request, with nothing saved on the way.
        if (holds.isHeld(userId)) {
            requests.recordOutcome(userId, "HELD", null);
            return ResponseEntity.ok(current(userId));
        }
        try {
            for (Step step : steps.steps()) {
                step.action().apply(userId);
                failpoints.hit(step.name(), userId);
                if (step.name().equals(steps.firstRemoval())) {
                    failpoints.waitIfPausedHalfway(userId);
                }
            }
        } catch (RuntimeException e) {
            requests.recordOutcome(userId, "NEEDS_ATTENTION", e.toString());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(current(userId));
        }
        requests.recordOutcome(userId, "COMPLETE", null);
        return ResponseEntity.ok(current(userId));
    }

    @GetMapping("/deletion")
    DeletionRequests.Status status(@PathVariable UUID userId) {
        return current(userId);
    }

    record Hold(String reason) {
    }

    /** From here on, whatever is still there is to be kept. */
    @PostMapping("/hold")
    @ResponseStatus(HttpStatus.CREATED)
    void hold(@PathVariable UUID userId, @RequestBody Hold hold) {
        holds.place(userId, hold.reason());
    }

    private DeletionRequests.Status current(UUID userId) {
        return requests.status(userId).orElseGet(() -> new DeletionRequests.Status("NONE", 0, null, null));
    }
}
