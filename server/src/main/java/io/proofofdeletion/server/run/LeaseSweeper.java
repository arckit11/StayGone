package io.proofofdeletion.server.run;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.ServerProperties;
import io.proofofdeletion.server.db.Tenant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * A run whose runner has stopped sending heartbeats is marked interrupted and queued again. Cleaning up is the
 * runner side's job: the watchdog removes faults, and the next attempt empties the stores before it starts.
 */
@Component
public class LeaseSweeper {

    private static final Logger log = LoggerFactory.getLogger(LeaseSweeper.class);

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Runs runs;
    private final ServerProperties properties;

    LeaseSweeper(JdbcClient jdbc, Tenant tenant, Runs runs, ServerProperties properties) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.runs = runs;
        this.properties = properties;
    }

    @Scheduled(fixedDelay = 1000)
    public void sweep() {
        var expired = jdbc.sql("SELECT run_id, workspace_id FROM pod_expired_leases()")
                .query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .list();
        expired.forEach(entry -> interrupt(entry.getValue(), entry.getKey()));
    }

    private void interrupt(UUID workspace, UUID run) {
        tenant.run(workspace, () -> {
            // Checked again: a heartbeat may have arrived since the list was made.
            var attempt = jdbc.sql("""
                            UPDATE run SET lease_token = NULL, lease_until = NULL,
                                   state = CASE WHEN attempt >= ? THEN 'ABANDONED' ELSE 'QUEUED' END,
                                   finished_at = CASE WHEN attempt >= ? THEN now() END
                             WHERE id = ? AND state = 'RUNNING' AND lease_until < now()
                            RETURNING attempt
                            """)
                    .params(properties.maxAttempts(), properties.maxAttempts(), run)
                    .query(Integer.class).optional();
            attempt.ifPresent(number -> {
                String next = number >= properties.maxAttempts() ? "abandoned after " + number + " attempts"
                        : "queued again";
                runs.addEvent(workspace, run, number, Runs.SERVER_SEQ, "INTERRUPTED", null,
                        "The runner stopped answering; the run was interrupted and " + next, null, Instant.now());
                log.info("Run {} interrupted on attempt {}: {}", run, number, next);
            });
        });
    }
}
