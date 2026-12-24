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

/** The erased users a runner is rechecking, as hashes, with those that came back first. */
@RestController
class WatchController {

    record Result(String subject, String store, String state, Instant checkedAt, Instant returnedAt) {
    }

    record Summary(int users, int returned, List<Result> results) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;

    WatchController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
    }

    @GetMapping("/api/workspaces/{workspace}/environments/{environment}/watch")
    Summary watch(@PathVariable UUID workspace, @PathVariable UUID environment,
                  @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> {
            var counts = jdbc.sql("""
                            SELECT count(DISTINCT subject_hash),
                                   count(DISTINCT subject_hash) FILTER (WHERE state = 'RETURNED')
                              FROM watch_result WHERE environment_id = ?
                            """)
                    .param(environment).query((rs, row) -> new int[] {rs.getInt(1), rs.getInt(2)}).single();
            var results = jdbc.sql("""
                            SELECT subject_hash, store, state, checked_at, returned_at FROM watch_result
                             WHERE environment_id = ?
                             ORDER BY (state = 'RETURNED') DESC, (returned_at IS NOT NULL) DESC, checked_at DESC
                             LIMIT 200
                            """)
                    .param(environment)
                    .query((rs, row) -> new Result(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getTimestamp(4).toInstant(),
                            rs.getTimestamp(5) == null ? null : rs.getTimestamp(5).toInstant()))
                    .list();
            return new Summary(counts[0], counts[1], results);
        });
    }
}
