package io.proofofdeletion.sample.deletion;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.DeletionLedger;
import io.proofofdeletion.sample.guard.LegalHolds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Sweeps recently erased users again. A request that timed out can still reach a store later; this limits how long
 * such a write survives. It does not make it impossible.
 */
@Component
class Resweeper {

    private static final Logger log = LoggerFactory.getLogger(Resweeper.class);

    private final DeletionLedger ledger;
    private final LegalHolds holds;
    private final DeletionSteps steps;
    private final PodProperties properties;

    Resweeper(DeletionLedger ledger, LegalHolds holds, DeletionSteps steps, PodProperties properties) {
        this.ledger = ledger;
        this.holds = holds;
        this.steps = steps;
        this.properties = properties;
    }

    @Scheduled(initialDelayString = "${pod.resweep-interval}", fixedDelayString = "${pod.resweep-interval}")
    void resweep() {
        if (!properties.uses("second-sweep")) {
            return;
        }
        for (var user : ledger.erasedWithin(properties.resweepWindow())) {
            try {
                if (!holds.isHeld(user)) {
                    steps.sweep(user);
                }
            } catch (RuntimeException e) {
                log.warn("Repeat sweep failed, will try again: {}", e.toString());
                return;
            }
        }
    }
}
