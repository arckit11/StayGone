package io.proofofdeletion.guard;

import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Write, then check. Asking the ledger before a write is not enough, because a deletion can land between the
 * question and the write. Asking after it, and undoing the write, leaves no such gap, as long as the deletion
 * records the user in the ledger before it removes anything.
 *
 * <p>If the ledger cannot answer, the write is undone and the failure passed on.
 */
public final class CheckedWrite {

    private final DeletionLedger ledger;

    public CheckedWrite(DeletionLedger ledger) {
        this.ledger = ledger;
    }

    /** @return false if the user has been erased, and the write was undone */
    public boolean write(String subject, Runnable write, Runnable undo) {
        return write(List.of(subject), () -> {
            write.run();
            return null;
        }, ignored -> undo.run());
    }

    /**
     * For a write holding several users' data, such as an answer drawn from many records.
     *
     * @param undo given what the write returned, for instance the key it wrote to
     * @return false if any of them has been erased, and the write was undone
     */
    public <T> boolean write(Collection<String> subjects, Supplier<T> write, Consumer<? super T> undo) {
        T written = write.get();
        boolean erased;
        try {
            erased = ledger.anyErased(subjects);
        } catch (RuntimeException e) {
            undo.accept(written);
            throw e;
        }
        if (erased) {
            undo.accept(written);
        }
        return !erased;
    }
}
