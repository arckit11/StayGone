package io.proofofdeletion.server.workspace;

import java.util.List;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** An environment's data map: what the runner suggested, and what a person made of it. */
@RestController
@RequestMapping("/api/workspaces/{workspace}/environments/{environment}/data-map")
class DataMapController {

    record Field(String store, String type, String field, String category, String source, String status) {
    }

    record Decision(String store, String type, String field, String status) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;

    DataMapController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
    }

    @GetMapping
    List<Field> list(@PathVariable UUID workspace, @PathVariable UUID environment,
                     @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT store, type, field, category, source, status FROM data_map
                         WHERE environment_id = ? ORDER BY store, type, field
                        """)
                .param(environment)
                .query((rs, row) -> new Field(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6)))
                .list());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void decide(@PathVariable UUID workspace, @PathVariable UUID environment,
                @AuthenticationPrincipal Account account, @RequestBody Decision decision) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        if (!"confirmed".equals(decision.status()) && !"rejected".equals(decision.status())) {
            throw ApiException.badRequest("Confirm or reject the suggestion");
        }
        tenant.run(workspace, () -> {
            if (jdbc.sql("""
                            UPDATE data_map SET status = ?, decided_by = ?, decided_at = now()
                             WHERE environment_id = ? AND store = ? AND type = ? AND field = ?
                            """)
                    .params(decision.status(), account.id(), environment, decision.store(), decision.type(),
                            decision.field())
                    .update() == 0) {
                throw ApiException.notFound();
            }
            workspaces.audit(workspace, account.id(), "data-map." + decision.status(),
                    decision.store() + " " + decision.type() + "." + decision.field());
        });
    }
}
