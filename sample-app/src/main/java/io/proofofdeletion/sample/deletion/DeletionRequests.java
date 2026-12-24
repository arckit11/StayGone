package io.proofofdeletion.sample.deletion;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.GuardDatabase;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** The saved state of each deletion, so that it can resume from any step. */
@Component
class DeletionRequests {

    /** How long a worker may hold a request before another may take it over. */
    private static final Duration LEASE = Duration.ofSeconds(10);

    record Claim(UUID id, UUID subject, int version) {
    }

    record Status(String state, int attempts, String lastError, Instant completedAt) {
    }

    private final GuardDatabase database;
    private final PodProperties properties;

    DeletionRequests(GuardDatabase database, PodProperties properties) {
        this.database = database;
        this.properties = properties;
    }

    private JdbcClient jdbc() {
        return database.jdbc();
    }

    /** Asking again for the same user changes nothing. */
    void open(UUID subject) {
        jdbc().sql("""
                        INSERT INTO deletion_request (id, subject_id, state, deadline, next_attempt_at)
                        VALUES (?, ?, 'PENDING', now() + make_interval(secs => ?), now())
                        ON CONFLICT (subject_id) DO NOTHING
                        """)
                .params(UUID.randomUUID(), subject, (double) properties.deletionDeadline().toSeconds())
                .update();
    }

    /** For normal mode, which keeps no progress: only how the one attempt ended. */
    void recordOutcome(UUID subject, String state, String error) {
        open(subject);
        jdbc().sql("""
                        UPDATE deletion_request SET state = ?,
                               completed_at = CASE WHEN ? = 'COMPLETE' THEN now() END
                         WHERE subject_id = ?
                        """)
                .params(state, state, subject).update();
        if (error != null) {
            jdbc().sql("""
                            INSERT INTO deletion_step (request_id, store, state, attempts, last_error)
                            SELECT id, 'request', 'FAILED', 1, ? FROM deletion_request WHERE subject_id = ?
                            ON CONFLICT DO NOTHING
                            """)
                    .params(error, subject).update();
        }
    }

    List<Claim> claim(int limit) {
        return jdbc().sql("""
                        UPDATE deletion_request SET state = 'IN_PROGRESS', version = version + 1,
                               next_attempt_at = now() + make_interval(secs => ?)
                         WHERE id IN (SELECT id FROM deletion_request
                                       WHERE state IN ('PENDING', 'IN_PROGRESS') AND next_attempt_at <= now()
                                       ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED)
                        RETURNING id, subject_id, version
                        """)
                .params((double) LEASE.toSeconds(), limit)
                .query((rs, row) -> new Claim(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3)))
                .list();
    }

    Set<String> doneSteps(Claim claim) {
        return jdbc().sql("SELECT store FROM deletion_step WHERE request_id = ? AND state = 'DONE'")
                .param(claim.id()).query(String.class).list().stream().collect(Collectors.toSet());
    }

    /** @return false if another worker has taken the request over */
    boolean stepDone(Claim claim, String step) {
        return database.transaction().execute(status -> {
            if (!renew(claim)) {
                return false;
            }
            jdbc().sql("""
                            INSERT INTO deletion_step (request_id, store, state, attempts) VALUES (?, ?, 'DONE', 1)
                            ON CONFLICT (request_id, store)
                            DO UPDATE SET state = 'DONE', attempts = deletion_step.attempts + 1, last_error = NULL
                            """)
                    .params(claim.id(), step).update();
            return true;
        });
    }

    void stepFailed(Claim claim, String step, String error) {
        database.transaction().executeWithoutResult(status -> {
            if (!renew(claim)) {
                return;
            }
            int attempts = jdbc().sql("""
                            INSERT INTO deletion_step (request_id, store, state, attempts, last_error)
                            VALUES (?, ?, 'FAILED', 1, ?)
                            ON CONFLICT (request_id, store)
                            DO UPDATE SET state = 'FAILED', attempts = deletion_step.attempts + 1,
                                          last_error = excluded.last_error
                            RETURNING attempts
                            """)
                    .params(claim.id(), step, error).query(Integer.class).single();
            retryLater(claim, Duration.ofMillis(Math.min(200L << Math.min(attempts, 10), 5000)));
        });
    }

    /** Tries again after a pause, or gives up and asks for a person once the deadline has passed. */
    void retryLater(Claim claim, Duration pause) {
        jdbc().sql("""
                        UPDATE deletion_request SET next_attempt_at = ?,
                               state = CASE WHEN now() > deadline THEN 'NEEDS_ATTENTION' ELSE state END
                         WHERE id = ? AND version = ?
                        """)
                .params(Timestamp.from(Instant.now().plus(pause)), claim.id(), claim.version()).update();
    }

    void finish(Claim claim, String state) {
        jdbc().sql("""
                        UPDATE deletion_request SET state = ?,
                               completed_at = CASE WHEN ? = 'COMPLETE' THEN now() END
                         WHERE id = ? AND version = ?
                        """)
                .params(state, state, claim.id(), claim.version()).update();
    }

    Optional<Status> status(UUID subject) {
        return jdbc().sql("""
                        SELECT r.state, r.completed_at, coalesce(sum(s.attempts), 0),
                               max(s.last_error)
                          FROM deletion_request r LEFT JOIN deletion_step s ON s.request_id = r.id
                         WHERE r.subject_id = ? GROUP BY r.id
                        """)
                .param(subject)
                .query((rs, row) -> new Status(rs.getString(1), rs.getInt(3), rs.getString(4),
                        rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant()))
                .optional();
    }

    private boolean renew(Claim claim) {
        return jdbc().sql("""
                        UPDATE deletion_request SET next_attempt_at = now() + make_interval(secs => ?)
                         WHERE id = ? AND version = ?
                        """)
                .params((double) LEASE.toSeconds(), claim.id(), claim.version()).update() == 1;
    }
}
