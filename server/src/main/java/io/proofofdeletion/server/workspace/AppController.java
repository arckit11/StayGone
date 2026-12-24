package io.proofofdeletion.server.workspace;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.Crypto;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import org.springframework.dao.DuplicateKeyException;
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

/** Apps, their environments and the runners that serve them. */
@RestController
@RequestMapping("/api/workspaces/{workspace}")
class AppController {

    private static final Duration ONLINE_WITHIN = Duration.ofSeconds(15);
    private static final Duration REGISTRATION_VALID = Duration.ofHours(1);

    record NewApp(String name) {
    }

    record NewEnvironment(String name, String kind) {
    }

    record NewRunner(String name) {
    }

    record Runner(UUID id, String name, boolean registered, boolean online, Instant lastSeen, List<String> stores,
                  List<Integer> scenarios) {
    }

    record Environment(UUID id, String name, String kind, List<Runner> runners, String lastRunState,
                       UUID lastRunId, int openFailures, int queued) {
    }

    record App(UUID id, String name, List<Environment> environments) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;

    AppController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
    }

    /** Each app's latest result, open failures and upcoming runs. */
    @GetMapping("/apps")
    List<App> list(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> {
            var apps = new ArrayList<App>();
            jdbc.sql("SELECT id, name FROM app ORDER BY created_at")
                    .query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getString(2))).list()
                    .forEach(app -> apps.add(new App(app.getKey(), app.getValue(), environments(app.getKey()))));
            return apps;
        });
    }

    private List<Environment> environments(UUID app) {
        return jdbc.sql("""
                        SELECT e.id, e.name, e.kind, last.state, last.id,
                               (SELECT count(*) FROM finding f JOIN run r ON r.id = f.run_id
                                 WHERE r.id = last.id) AS open_failures,
                               (SELECT count(*) FROM run q WHERE q.environment_id = e.id AND q.state = 'QUEUED')
                          FROM environment e
                          LEFT JOIN LATERAL (SELECT id, state FROM run r WHERE r.environment_id = e.id
                                              ORDER BY created_at DESC LIMIT 1) last ON true
                         WHERE e.app_id = ? ORDER BY e.name
                        """)
                .param(app)
                .query((rs, row) -> {
                    var id = rs.getObject(1, UUID.class);
                    return new Environment(id, rs.getString(2), rs.getString(3), runners(id), rs.getString(4),
                            rs.getObject(5, UUID.class), rs.getInt(6), rs.getInt(7));
                })
                .list();
    }

    private List<Runner> runners(UUID environment) {
        return jdbc.sql("""
                        SELECT id, name, public_key IS NOT NULL, last_seen, stores, scenarios FROM runner
                         WHERE environment_id = ? ORDER BY created_at
                        """)
                .param(environment).query((rs, row) -> runner(rs)).list();
    }

    private static Runner runner(ResultSet rs) throws SQLException {
        Instant seen = rs.getTimestamp(4) == null ? null : rs.getTimestamp(4).toInstant();
        String stores = rs.getString(5);
        return new Runner(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3),
                seen != null && seen.isAfter(Instant.now().minus(ONLINE_WITHIN)), seen,
                stores.isEmpty() ? List.of() : List.of(stores.split(",")),
                rs.getString(6).isEmpty() ? List.of()
                        : java.util.Arrays.stream(rs.getString(6).split(",")).map(Integer::valueOf).toList());
    }

    @PostMapping("/apps")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> createApp(@PathVariable UUID workspace, @AuthenticationPrincipal Account account,
                                @RequestBody NewApp app) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        String name = required(app.name());
        var id = UUID.randomUUID();
        try {
            tenant.run(workspace, () -> {
                jdbc.sql("INSERT INTO app (id, workspace_id, name) VALUES (?, ?, ?)")
                        .params(id, workspace, name).update();
                workspaces.audit(workspace, account.id(), "app.create", name);
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("There is already an app of that name");
        }
        return Map.of("id", id);
    }

    @PostMapping("/apps/{app}/environments")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> createEnvironment(@PathVariable UUID workspace, @PathVariable UUID app,
                                        @AuthenticationPrincipal Account account,
                                        @RequestBody NewEnvironment environment) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        String name = required(environment.name());
        if (!"test".equals(environment.kind()) && !"production".equals(environment.kind())) {
            throw ApiException.badRequest("The kind is test or production");
        }
        var id = UUID.randomUUID();
        try {
            tenant.run(workspace, () -> {
                // Row-level security hides other workspaces' apps, so this also refuses theirs.
                requireRow("app", app);
                jdbc.sql("INSERT INTO environment (id, workspace_id, app_id, name, kind) VALUES (?, ?, ?, ?, ?)")
                        .params(id, workspace, app, name, environment.kind()).update();
                workspaces.audit(workspace, account.id(), "environment.create", name + " " + environment.kind());
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("That app already has an environment of that name");
        }
        return Map.of("id", id);
    }

    /** The token is shown once; only its hash is kept. */
    @PostMapping("/environments/{environment}/runners")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> createRunner(@PathVariable UUID workspace, @PathVariable UUID environment,
                                     @AuthenticationPrincipal Account account, @RequestBody NewRunner runner) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        String name = required(runner.name());
        var id = UUID.randomUUID();
        String token = Crypto.token();
        tenant.run(workspace, () -> {
            requireRow("environment", environment);
            jdbc.sql("""
                            INSERT INTO runner (id, workspace_id, environment_id, name, registration_token_hash,
                                                registration_expires_at)
                            VALUES (?, ?, ?, ?, ?, ?)
                            """)
                    .params(id, workspace, environment, name, Crypto.sha256Hex(token),
                            Timestamp.from(Instant.now().plus(REGISTRATION_VALID)))
                    .update();
            workspaces.audit(workspace, account.id(), "runner.create", name);
        });
        return Map.of("id", id, "registrationToken", token);
    }

    private void requireRow(String table, UUID id) {
        if (!jdbc.sql("SELECT EXISTS (SELECT 1 FROM " + table + " WHERE id = ?)").param(id)
                .query(Boolean.class).single()) {
            throw ApiException.notFound();
        }
    }

    private static String required(String name) {
        if (name == null || name.isBlank() || name.length() > 80) {
            throw ApiException.badRequest("Give a name of up to 80 characters");
        }
        return name.strip();
    }
}
