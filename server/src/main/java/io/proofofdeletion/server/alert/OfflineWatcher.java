package io.proofofdeletion.server.alert;

import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.db.Tenant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Tells a workspace once when a runner has not been heard from for ten minutes. */
@Component
class OfflineWatcher {

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Alerts alerts;

    OfflineWatcher(JdbcClient jdbc, Tenant tenant, Alerts alerts) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.alerts = alerts;
    }

    @Scheduled(fixedDelay = 60_000)
    void check() {
        var offline = jdbc.sql("SELECT runner_id, workspace_id FROM pod_offline_runners()")
                .query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .list();
        offline.forEach(runner -> tenant.run(runner.getValue(), () -> jdbc.sql("""
                        UPDATE runner SET offline_alerted = true
                         WHERE id = ? AND NOT offline_alerted AND last_seen < now() - interval '10 minutes'
                        RETURNING name
                        """)
                .param(runner.getKey()).query(String.class).optional()
                .ifPresent(name -> alerts.queue(runner.getValue(), Map.of("kind", "runner-offline", "runnerId",
                        runner.getKey(), "text", "Proof of deletion: the runner \"" + name + "\" is offline")))));
    }
}
