package io.proofofdeletion.guard;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A backup taken before a deletion still holds the user. Run this after a restore and before the database takes
 * traffic. Running it on every start is simplest, since an app cannot tell from inside whether it was restored.
 */
public final class RestoreGate {

    private final DeletionLedger ledger;
    private final Predicate<String> held;

    public RestoreGate(DeletionLedger ledger) {
        this(ledger, subject -> false);
    }

    public RestoreGate(DeletionLedger ledger, Predicate<String> held) {
        this.ledger = ledger;
        this.held = held;
    }

    /** @param remove removes these users' data from the restored database; it is not called for none */
    public void apply(Consumer<List<String>> remove) {
        var erased = ledger.everyone().stream().filter(held.negate()).toList();
        if (!erased.isEmpty()) {
            remove.accept(erased);
        }
    }
}
