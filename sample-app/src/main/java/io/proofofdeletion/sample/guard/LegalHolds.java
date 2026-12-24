package io.proofofdeletion.sample.guard;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * Data that must be kept. A hold means: stop erasing this person, and keep whatever is still there when the hold
 * is accepted. The answer cache is exempt, being a copy that expires by itself.
 */
@Component
public class LegalHolds {

    private final GuardDatabase database;

    LegalHolds(GuardDatabase database) {
        this.database = database;
    }

    public void place(UUID subject, String reason) {
        database.jdbc().sql("INSERT INTO legal_hold (subject_id, scope, reason) VALUES (?, 'all', ?)")
                .params(subject, reason).update();
    }

    public boolean isHeld(UUID subject) {
        return database.jdbc().sql("""
                        SELECT EXISTS (SELECT 1 FROM legal_hold
                                        WHERE subject_id = ? AND (expires_at IS NULL OR expires_at > now()))
                        """)
                .param(subject).query(Boolean.class).single();
    }

    public List<UUID> held() {
        return database.jdbc().sql("""
                        SELECT DISTINCT subject_id FROM legal_hold WHERE expires_at IS NULL OR expires_at > now()
                        """)
                .query(UUID.class).list();
    }
}
