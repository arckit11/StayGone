package io.proofofdeletion.sample.outbox;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Records an event in the same transaction as the change it describes. Adapted from Surge Seat. */
@Component
public class Outbox {

    public static final String TOPIC = "tickets";

    private final JdbcClient jdbc;

    Outbox(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void append(UUID userId, String payload) {
        jdbc.sql("INSERT INTO outbox_events (user_id, payload) VALUES (?, ?)").params(userId, payload).update();
    }

    /** Cancels events that have not been sent yet. */
    public void discard(UUID userId) {
        jdbc.sql("DELETE FROM outbox_events WHERE user_id = ?").param(userId).update();
    }
}
