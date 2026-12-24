package io.proofofdeletion.sample.guard;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;

/** Which shared objects each user's data went into. */
@Component
public class Artifacts {

    private final GuardDatabase database;

    Artifacts(GuardDatabase database) {
        this.database = database;
    }

    public void record(UUID subject, String store, String object, String derivedFrom) {
        database.jdbc().sql("""
                        INSERT INTO artifact (subject_id, store, object_id, derived_from) VALUES (?, ?, ?, ?)
                        ON CONFLICT DO NOTHING
                        """)
                .params(subject, store, object, derivedFrom).update();
    }

    public List<String> objects(UUID subject, String store) {
        return database.jdbc().sql("SELECT object_id FROM artifact WHERE subject_id = ? AND store = ?")
                .params(subject, store).query(String.class).list();
    }

    public void forget(UUID subject, String store) {
        database.jdbc().sql("DELETE FROM artifact WHERE subject_id = ? AND store = ?").params(subject, store).update();
    }
}
