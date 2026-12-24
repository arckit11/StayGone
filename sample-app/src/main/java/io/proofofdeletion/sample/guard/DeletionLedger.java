package io.proofofdeletion.sample.guard;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The IDs of erased users. Once an ID is here, new writes for it are refused and late ones are removed. */
@Component
public class DeletionLedger {

    private final GuardDatabase database;
    private final JsonMapper json;

    DeletionLedger(GuardDatabase database, JsonMapper json) {
        this.database = database;
        this.json = json;
    }

    public boolean isErased(UUID subject) {
        return database.jdbc().sql("SELECT EXISTS (SELECT 1 FROM deletion_ledger WHERE subject_id = ?)")
                .param(subject).query(Boolean.class).single();
    }

    /** @param positions the end of each topic partition now, which consumers must pass before the last sweep */
    public void record(UUID subject, Map<Integer, Long> positions) {
        database.jdbc().sql("""
                        INSERT INTO deletion_ledger (subject_id, topic_positions) VALUES (?, ?::jsonb)
                        ON CONFLICT (subject_id) DO NOTHING
                        """)
                .params(subject, json.writeValueAsString(positions)).update();
    }

    public Optional<Map<Integer, Long>> positions(UUID subject) {
        return database.jdbc().sql("SELECT topic_positions::text FROM deletion_ledger WHERE subject_id = ?")
                .param(subject).query(String.class).optional()
                .map(text -> {
                    Map<String, Long> raw = json.readValue(text, new TypeReference<Map<String, Long>>() { });
                    Map<Integer, Long> positions = new HashMap<>();
                    raw.forEach((partition, offset) -> positions.put(Integer.valueOf(partition), offset));
                    return positions;
                });
    }

    public List<UUID> everyone() {
        return database.jdbc().sql("SELECT subject_id FROM deletion_ledger").query(UUID.class).list();
    }

    public List<UUID> erasedWithin(Duration window) {
        return database.jdbc().sql("""
                        SELECT subject_id FROM deletion_ledger WHERE erased_at > now() - make_interval(secs => ?)
                        """)
                .param((double) window.toSeconds()).query(UUID.class).list();
    }
}
