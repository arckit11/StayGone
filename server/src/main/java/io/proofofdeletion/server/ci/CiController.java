package io.proofofdeletion.server.ci;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.Crypto;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.run.RunQueue;
import io.proofofdeletion.server.run.Runs;
import io.proofofdeletion.server.workspace.Role;
import io.proofofdeletion.server.workspace.Workspaces;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** What a CI job can do, and the tokens that let it: queue a run in one test environment, and read it. */
@RestController
@RequestMapping("/api")
class CiController {

    record Token(UUID id, String name, Instant createdAt, Instant lastUsed) {
    }

    record NewToken(String name) {
    }

    record Request(int scenario, String mode, Long seed, Integer users, Integer deletes) {
    }

    record Outcome(Runs.Run run, List<Runs.Finding> findings) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final RunQueue queue;
    private final Runs runs;

    CiController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, RunQueue queue, Runs runs) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.queue = queue;
        this.runs = runs;
    }

    @GetMapping("/workspaces/{workspace}/environments/{environment}/ci-tokens")
    List<Token> list(@PathVariable UUID workspace, @PathVariable UUID environment,
                     @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT id, name, created_at, last_used FROM ci_token WHERE environment_id = ?
                         ORDER BY created_at
                        """)
                .param(environment)
                .query((rs, row) -> new Token(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant(),
                        rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant()))
                .list());
    }

    /** The token is shown once; only its hash is kept. */
    @PostMapping("/workspaces/{workspace}/environments/{environment}/ci-tokens")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> create(@PathVariable UUID workspace, @PathVariable UUID environment,
                               @AuthenticationPrincipal Account account, @RequestBody NewToken request) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        if (request.name() == null || request.name().isBlank() || request.name().length() > 80) {
            throw ApiException.badRequest("Give a name of up to 80 characters");
        }
        var id = UUID.randomUUID();
        String token = "podci_" + Crypto.token();
        tenant.run(workspace, () -> {
            String kind = jdbc.sql("SELECT kind FROM environment WHERE id = ?").param(environment)
                    .query(String.class).optional().orElseThrow(ApiException::notFound);
            if (!kind.equals("test")) {
                throw ApiException.badRequest("CI runs tests, and tests are never run in production");
            }
            jdbc.sql("""
                            INSERT INTO ci_token (id, workspace_id, environment_id, name, token_hash, created_by)
                            VALUES (?, ?, ?, ?, ?, ?)
                            """)
                    .params(id, workspace, environment, request.name().strip(), Crypto.sha256Hex(token), account.id())
                    .update();
            workspaces.audit(workspace, account.id(), "ci-token.create", request.name().strip());
        });
        return Map.of("id", id, "token", token);
    }

    @DeleteMapping("/workspaces/{workspace}/ci-tokens/{token}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void revoke(@PathVariable UUID workspace, @PathVariable UUID token, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        tenant.run(workspace, () -> {
            if (jdbc.sql("DELETE FROM ci_token WHERE id = ?").param(token).update() == 0) {
                throw ApiException.notFound();
            }
            workspaces.audit(workspace, account.id(), "ci-token.revoke", token.toString());
        });
    }

    /** Queues a run in the token's own environment, whatever else the request says. */
    @PostMapping("/ci/runs")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> start(@AuthenticationPrincipal CiTokens.Identity token, @RequestBody Request request) {
        var id = queue.add(token.workspaceId(), token.createdBy(), new RunQueue.NewRun(token.environmentId(),
                request.scenario(), request.mode(), request.seed(), request.users(), request.deletes(), null));
        tenant.run(token.workspaceId(), () -> jdbc.sql("UPDATE ci_token SET last_used = now() WHERE id = ?")
                .param(token.tokenId()).update());
        return Map.of("id", id);
    }

    @GetMapping("/ci/runs/{run}")
    Outcome outcome(@AuthenticationPrincipal CiTokens.Identity token, @PathVariable UUID run) {
        return tenant.in(token.workspaceId(), () -> {
            var found = runs.find(run).filter(r -> r.environmentId().equals(token.environmentId()))
                    .orElseThrow(ApiException::notFound);
            return new Outcome(found, runs.findings(run));
        });
    }
}
