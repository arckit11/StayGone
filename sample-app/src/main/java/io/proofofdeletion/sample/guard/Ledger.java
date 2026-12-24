package io.proofofdeletion.sample.guard;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import io.proofofdeletion.guard.CheckedWrite;
import io.proofofdeletion.guard.DeletionLedger;
import io.proofofdeletion.guard.RestoreGate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * This app's use of the guard library: its ledger, checked write and restore gate, with user IDs as UUIDs. With
 * each entry it keeps how far the event log had got, which the last sweep waits for.
 */
@Component
public class Ledger {

    private final DeletionLedger ledger;
    private final CheckedWrite checked;
    private final JsonMapper json;

    Ledger(GuardDatabase database, JsonMapper json) {
        this.ledger = new DeletionLedger(database.dataSource());
        this.checked = new CheckedWrite(ledger);
        this.json = json;
    }

    public boolean isErased(UUID subject) {
        return ledger.isErased(subject.toString());
    }

    /** @param positions the end of each topic partition now, which consumers must pass before the last sweep */
    public void record(UUID subject, Map<Integer, Long> positions) {
        ledger.record(subject.toString(), json.writeValueAsString(positions));
    }

    public Optional<Map<Integer, Long>> positions(UUID subject) {
        return ledger.details(subject.toString()).map(text -> {
            Map<String, Long> raw = json.readValue(text, new TypeReference<Map<String, Long>>() { });
            Map<Integer, Long> positions = new HashMap<>();
            raw.forEach((partition, offset) -> positions.put(Integer.valueOf(partition), offset));
            return positions;
        });
    }

    public List<UUID> erasedWithin(Duration window) {
        return ledger.erasedWithin(window).stream().map(UUID::fromString).toList();
    }

    /** @return false if any of these users has been erased, and the write was undone */
    public <T> boolean checkedWrite(Collection<UUID> subjects, Supplier<T> write, Consumer<? super T> undo) {
        return checked.write(subjects.stream().map(UUID::toString).toList(), write, undo);
    }

    public void restoreGate(Predicate<UUID> held, Consumer<List<UUID>> remove) {
        new RestoreGate(ledger, subject -> held.test(UUID.fromString(subject)))
                .apply(erased -> remove.accept(erased.stream().map(UUID::fromString).toList()));
    }
}
