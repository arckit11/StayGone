package io.proofofdeletion.guard;

import java.util.function.Predicate;

/**
 * For whatever copies events into another store, so that a delayed, replayed or retried event does not put an
 * erased user back. Commit the event only after {@link #handle} returns; a failure then means it comes again.
 */
public final class ConsumerFilter {

    private final DeletionLedger ledger;
    private final Predicate<String> held;

    public ConsumerFilter(DeletionLedger ledger) {
        this(ledger, subject -> false);
    }

    /** @param held users under a legal hold, whose remaining data is neither added to nor removed */
    public ConsumerFilter(DeletionLedger ledger, Predicate<String> held) {
        this.ledger = ledger;
        this.held = held;
    }

    /**
     * @param apply  writes what the event says
     * @param remove removes all this consumer holds of the user; it must be safe to run when there is nothing
     */
    public void handle(String subject, Runnable apply, Runnable remove) {
        if (ledger.isErased(subject)) {
            if (!held.test(subject)) {
                remove.run();   // an earlier attempt may have written before it failed
            }
            return;
        }
        apply.run();
        // The deletion can land between the question above and the write.
        if (ledger.isErased(subject) && !held.test(subject)) {
            remove.run();
        }
    }
}
