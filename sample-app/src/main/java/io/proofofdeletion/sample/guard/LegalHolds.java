package io.proofofdeletion.sample.guard;

import java.util.UUID;

import org.springframework.stereotype.Component;

/** Data that must be kept. A held user is not deleted; the request says so instead. */
@Component
public class LegalHolds {

    private final GuardDatabase database;

    LegalHolds(GuardDatabase database) {
        this.database = database;
    }

    public boolean isHeld(UUID subject) {
        return database.jdbc().sql("""
                        SELECT EXISTS (SELECT 1 FROM legal_hold
                                        WHERE subject_id = ? AND (expires_at IS NULL OR expires_at > now()))
                        """)
                .param(subject).query(Boolean.class).single();
    }
}
