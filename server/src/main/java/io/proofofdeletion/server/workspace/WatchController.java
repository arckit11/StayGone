package io.proofofdeletion.server.workspace;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** The erased users the runners are rechecking, as hashes, with those that came back first. */
@RestController
class WatchController {

    record Result(String environment, String subject, String store, String state, Instant added, Instant checkedAt,
                  Instant returnedAt) {
    }

    /**
     * @param returned     users found again at the last look
     * @param everReturned users found again at any look, including those since erased once more
     * @param every        with {@code keep}, as the runner last said; null until it has
     */
    record Summary(int users, int returned, int everReturned, Instant lastChecked, Instant since, Integer every,
                   String keep, List<Result> results) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;

    WatchController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/workspaces/{workspace}/watch")
    Summary all(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> summary(null));
    }

    @GetMapping("/api/workspaces/{workspace}/environments/{environment}/watch")
    Summary watch(@PathVariable UUID workspace, @PathVariable UUID environment,
                  @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> summary(environment));
    }

    /** @param environment one environment, or all of the workspace's if null */
    private Summary summary(UUID environment) {
        String one = environment == null ? "" : " WHERE w.environment_id = ?";
        var totals = jdbc.sql("""
                        SELECT count(DISTINCT (w.environment_id, w.subject_hash)),
                               count(DISTINCT (w.environment_id, w.subject_hash)) FILTER (WHERE w.state = 'RETURNED'),
                               count(DISTINCT (w.environment_id, w.subject_hash))
                                   FILTER (WHERE w.returned_at IS NOT NULL),
                               max(w.checked_at), min(coalesce(w.added_at, w.checked_at)),
                               min(e.watch_every), min(e.watch_keep)
                          FROM watch_result w JOIN environment e ON e.id = w.environment_id
                        """ + one);
        // The users to show are chosen first, so that no one's row of stores is cut in half.
        var rows = jdbc.sql("""
                        WITH shown AS (
                            SELECT w.environment_id, w.subject_hash, bool_or(w.returned_at IS NOT NULL) AS back,
                                   max(coalesce(w.added_at, w.checked_at)) AS added
                              FROM watch_result w""" + one + """
                             GROUP BY w.environment_id, w.subject_hash
                             ORDER BY back DESC, added DESC LIMIT 50)
                        SELECT a.name || ' / ' || e.name, w.subject_hash, w.store, w.state, w.added_at, w.checked_at,
                               w.returned_at
                          FROM shown s
                          JOIN watch_result w ON w.environment_id = s.environment_id
                                             AND w.subject_hash = s.subject_hash
                          JOIN environment e ON e.id = w.environment_id JOIN app a ON a.id = e.app_id
                         ORDER BY s.back DESC, s.added DESC, w.subject_hash, w.store
                        """);
        if (environment != null) {
            totals = totals.param(environment);
            rows = rows.param(environment);
        }
        var results = rows.query((rs, row) -> new Result(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getString(4), instant(rs.getTimestamp(5)), instant(rs.getTimestamp(6)),
                instant(rs.getTimestamp(7)))).list();
        return totals.query((rs, row) -> new Summary(rs.getInt(1), rs.getInt(2), rs.getInt(3),
                instant(rs.getTimestamp(4)), instant(rs.getTimestamp(5)), rs.getObject(6, Integer.class),
                rs.getString(7), results)).single();
    }

    private static Instant instant(java.sql.Timestamp time) {
        return time == null ? null : time.toInstant();
    }
}
