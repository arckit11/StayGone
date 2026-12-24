package io.proofofdeletion.server.run;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.workspace.Role;
import io.proofofdeletion.server.workspace.Workspaces;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** What the screens sum up across runs. Every number here is counted from stored runs. */
@RestController
@RequestMapping("/api/workspaces/{workspace}")
class DashboardController {

    /** An app and its latest finished run, if it has one. */
    record AppStatus(UUID appId, String app, UUID runId, Integer runNumber, String state, Integer scenario,
                     Instant finishedAt, int cameBack, List<String> stores, boolean ciUsed) {
    }

    /** A rule that the latest run of a scenario still breaks. */
    record Failure(UUID runId, String app, int scenario, String mode, int rule, List<String> stores, int brokenRuns,
                   int runs, Instant lastSeen) {
    }

    record Overview(List<AppStatus> apps, List<Failure> failures) {
    }

    /** How one scenario has gone in one mode. */
    record ModeCount(String mode, int runs, int broughtBack, int broken) {
    }

    record Activity(Instant at, String who, String action, String detail) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final Runs runs;

    DashboardController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, Runs runs) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.runs = runs;
    }

    @GetMapping("/overview")
    Overview overview(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> new Overview(apps(), failures()));
    }

    private List<AppStatus> apps() {
        return jdbc.sql("""
                        SELECT a.id, a.name, last.id, last.number, last.state, last.scenario, last.finished_at,
                               coalesce((last.result->>'cameBack')::int, 0),
                               (SELECT string_agg(store, ',' ORDER BY store = 'kafka', n DESC, store) FROM
                                    (SELECT store, max(users_affected) AS n FROM finding
                                      WHERE run_id = last.id AND store <> '-' GROUP BY store) s),
                               EXISTS (SELECT 1 FROM ci_token t JOIN environment e ON e.id = t.environment_id
                                        WHERE e.app_id = a.id AND t.last_used IS NOT NULL)
                          FROM app a
                          LEFT JOIN LATERAL (SELECT r.* FROM run r JOIN environment e ON e.id = r.environment_id
                                              WHERE e.app_id = a.id AND r.state IN ('PASSED', 'BROKEN', 'INVALID')
                                              ORDER BY r.finished_at DESC LIMIT 1) last ON true
                         ORDER BY a.created_at
                        """)
                .query((rs, row) -> new AppStatus(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getObject(3, UUID.class), rs.getObject(4, Integer.class), rs.getString(5),
                        rs.getObject(6, Integer.class),
                        rs.getTimestamp(7) == null ? null : rs.getTimestamp(7).toInstant(), rs.getInt(8),
                        list(rs.getString(9)), rs.getBoolean(10)))
                .list();
    }

    /** Runs with guards switched off on purpose are not counted: they are tests of the runner. */
    private List<Failure> failures() {
        return jdbc.sql("""
                        WITH finished AS (
                            SELECT r.id, r.environment_id, r.scenario, r.mode, r.number, r.finished_at, a.name AS app
                              FROM run r JOIN environment e ON e.id = r.environment_id JOIN app a ON a.id = e.app_id
                             WHERE r.state IN ('PASSED', 'BROKEN') AND r.disabled_guards = ''),
                        latest AS (
                            SELECT DISTINCT ON (environment_id, scenario, mode) * FROM finished
                             ORDER BY environment_id, scenario, mode, number DESC)
                        SELECT l.id, l.app, l.scenario, l.mode, f.rule,
                               string_agg(f.store, ',' ORDER BY f.users_affected DESC, f.store)
                                   FILTER (WHERE f.store <> '-'),
                               (SELECT count(*) FROM finished x WHERE x.environment_id = l.environment_id
                                   AND x.scenario = l.scenario AND x.mode = l.mode
                                   AND EXISTS (SELECT 1 FROM finding g WHERE g.run_id = x.id AND g.rule = f.rule)),
                               (SELECT count(*) FROM finished x WHERE x.environment_id = l.environment_id
                                   AND x.scenario = l.scenario AND x.mode = l.mode),
                               l.finished_at
                          FROM latest l JOIN finding f ON f.run_id = l.id
                         GROUP BY l.id, l.app, l.scenario, l.mode, l.environment_id, l.finished_at, f.rule
                         ORDER BY (f.rule = 2) DESC, l.finished_at DESC, f.rule
                         LIMIT 100
                        """)
                .query((rs, row) -> new Failure(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3),
                        rs.getString(4), rs.getInt(5), list(rs.getString(6)), rs.getInt(7), rs.getInt(8),
                        rs.getTimestamp(9).toInstant()))
                .list();
    }

    /** The same scenario in the same environment, mode by mode: does the fix hold? */
    @GetMapping("/runs/{run}/modes")
    List<ModeCount> modes(@PathVariable UUID workspace, @PathVariable UUID run,
                          @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> {
            var found = runs.find(run).orElseThrow(ApiException::notFound);
            return jdbc.sql("""
                            SELECT mode, count(*),
                                   count(*) FILTER (WHERE (result->>'cameBack')::int > 0),
                                   count(*) FILTER (WHERE state = 'BROKEN')
                              FROM run WHERE environment_id = ? AND scenario = ? AND disabled_guards = ''
                               AND state IN ('PASSED', 'BROKEN')
                             GROUP BY mode
                            """)
                    .params(found.environmentId(), found.scenario())
                    .query((rs, row) -> new ModeCount(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4)))
                    .list();
        });
    }

    /** Who did what, newest first. Auditors are the ones who most need it. */
    @GetMapping("/activity")
    List<Activity> activity(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT l.at, a.email, l.action, l.detail FROM audit_log l
                          LEFT JOIN account a ON a.id = l.account_id ORDER BY l.id DESC LIMIT 20
                        """)
                .query((rs, row) -> new Activity(rs.getTimestamp(1).toInstant(), rs.getString(2), rs.getString(3),
                        rs.getString(4)))
                .list());
    }

    private static List<String> list(String text) {
        return text == null ? List.of() : Arrays.asList(text.split(","));
    }
}
