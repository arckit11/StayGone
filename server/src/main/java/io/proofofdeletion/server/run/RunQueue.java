package io.proofofdeletion.server.run;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.workspace.Workspaces;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Puts runs in the queue, for a person or for a CI job: the same checks for both. */
@Component
public class RunQueue {

    /** The built-in scenarios. A job can name nothing else. */
    public record Scenario(int number, String title, String rule) {
    }

    /** From 101 are those of a connected app, which has one way of deleting and no guards to switch off. */
    public static final List<Scenario> SCENARIOS = List.of(
            new Scenario(1, "A delayed \"ticket created\" event arrives after deletion", "Gone stays gone"),
            new Scenario(2, "A Kafka consumer is reset and replays old events", "Gone stays gone"),
            new Scenario(3, "A slow reader refills the cache after it was cleared", "Gone stays gone"),
            new Scenario(4, "The engine is killed after each workflow step", "Complete means gone; it finishes"),
            new Scenario(5, "Qdrant applies a delete but the reply is lost", "It finishes"),
            new Scenario(6, "Qdrant is unreachable during deletion", "Complete means gone"),
            new Scenario(7, "A dead-letter event is retried a day later", "Complete means gone; gone stays gone"),
            new Scenario(8, "A backup taken before the deletion is restored", "Gone stays gone"),
            new Scenario(9, "Embeddings are copied to a new model's collection during deletion", "Gone stays gone"),
            new Scenario(10, "A legal hold arrives halfway through a deletion", "Holds are respected"),
            new Scenario(101, "Users are deleted, with nothing going wrong", "Complete means gone"),
            new Scenario(102, "Users are changed while they are being deleted", "Gone stays gone"),
            new Scenario(103, "A backup from before the deletion is restored", "Gone stays gone"));

    private static final String CONNECTED = "connected";
    private static final Set<String> MODES = Set.of("normal", "retrying", "guarded");
    private static final Set<String> GUARDS = Set.of("ledger-filter", "write-then-check", "key-destroy",
            "second-sweep", "cancel-queued", "restore-gate", "hold-recheck");

    public record NewRun(UUID environmentId, int scenario, String mode, Long seed, Integer users, Integer deletes,
                         String disabledGuards) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;

    RunQueue(JdbcClient jdbc, Tenant tenant, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
    }

    /** @param account who asked, or whose token did; the caller has checked that they may */
    public UUID add(UUID workspace, UUID account, NewRun request) {
        boolean connected = request.scenario() > 100;
        int users = request.users() == null ? connected ? 50 : 500 : request.users();
        int deletes = request.deletes() == null ? connected ? 10 : 50 : request.deletes();
        long seed = request.seed() == null ? 1 : request.seed();
        String guards = request.disabledGuards() == null ? "" : request.disabledGuards().strip();
        String mode = connected && request.mode() == null ? CONNECTED : request.mode();
        if (request.environmentId() == null || mode == null
                || SCENARIOS.stream().noneMatch(s -> s.number() == request.scenario())
                || !(connected ? CONNECTED.equals(mode) : MODES.contains(mode))) {
            throw ApiException.badRequest("Name an environment, a scenario from 1 to 10 and a mode, "
                    + "or a connected app's scenario from 101 to 103");
        }
        if (users < 1 || users > 5000 || deletes < 1 || deletes > users) {
            throw ApiException.badRequest("Use 1 to 5000 users and delete no more than you create");
        }
        if (request.scenario() == 4 && deletes < 14) {
            throw ApiException.badRequest("Scenario 4 needs at least 14 deletions, one for each workflow step");
        }
        if (!guards.isEmpty() && (connected || !GUARDS.containsAll(Arrays.asList(guards.split(","))))) {
            throw ApiException.badRequest("Unknown guard");
        }
        var id = UUID.randomUUID();
        tenant.run(workspace, () -> {
            String kind = jdbc.sql("SELECT kind FROM environment WHERE id = ?").param(request.environmentId())
                    .query(String.class).optional().orElseThrow(ApiException::notFound);
            if (!kind.equals("test")) {
                throw ApiException.badRequest("Faults are never injected into production, "
                        + "which allows only watch mode");
            }
            jdbc.sql("SELECT pod_ensure_event_partition(now())").query((rs, row) -> "").single();
            // Locks the workspace's row until the run is in, so two runs never get the same number.
            int number = jdbc.sql("UPDATE workspace SET last_run_number = last_run_number + 1 WHERE id = ? "
                    + "RETURNING last_run_number").param(workspace).query(Integer.class).single();
            jdbc.sql("""
                            INSERT INTO run (id, workspace_id, environment_id, created_by, scenario, mode, seed,
                                             users, deletes, disabled_guards, state, number)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED', ?)
                            """)
                    .params(id, workspace, request.environmentId(), account, request.scenario(), mode, seed, users,
                            deletes, guards, number)
                    .update();
            workspaces.audit(workspace, account, "run.create", "scenario " + request.scenario() + " " + mode);
        });
        return id;
    }
}
