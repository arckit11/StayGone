package io.proofofdeletion.server.run;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.workspace.Role;
import io.proofofdeletion.server.workspace.Workspaces;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Running a set of scenarios in a test environment every day, at the same time. */
@RestController
@RequestMapping("/api/workspaces/{workspace}")
class ScheduleController {

    record Schedule(UUID environmentId, List<Integer> scenarios, String mode, int users, int deletes,
                    Instant nextAt) {
    }

    /** @param at the time of day in UTC, "HH:mm" */
    record NewSchedule(List<Integer> scenarios, String mode, Integer users, Integer deletes, String at) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final RunQueue queue;

    ScheduleController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, RunQueue queue) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.queue = queue;
    }

    @GetMapping("/schedules")
    List<Schedule> list(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT environment_id, scenarios, mode, users, deletes, next_at FROM schedule
                        """)
                .query((rs, row) -> new Schedule(rs.getObject(1, UUID.class), numbers(rs.getString(2)),
                        rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getTimestamp(6).toInstant()))
                .list());
    }

    @PutMapping("/environments/{environment}/schedule")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void set(@PathVariable UUID workspace, @PathVariable UUID environment, @AuthenticationPrincipal Account account,
             @RequestBody NewSchedule schedule) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        if (schedule.scenarios() == null || schedule.scenarios().isEmpty() || schedule.scenarios().size() > 13
                || schedule.mode() == null || schedule.at() == null
                || !schedule.at().matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw ApiException.badRequest("Choose scenarios, a mode and a time");
        }
        boolean connected = schedule.scenarios().stream().allMatch(n -> n != null && n > 100);
        boolean builtIn = schedule.scenarios().stream().allMatch(n -> n != null && n >= 1 && n <= 10);
        int users = schedule.users() == null ? connected ? 50 : 500 : schedule.users();
        int deletes = schedule.deletes() == null ? connected ? 10 : 50 : schedule.deletes();
        // The same limits as a run queued by hand, checked now and not in the middle of the night.
        if (!(connected ? "connected".equals(schedule.mode())
                : builtIn && List.of("normal", "retrying", "guarded").contains(schedule.mode()))
                || connected && !schedule.scenarios().stream().allMatch(n -> n <= 103)
                || users < 1 || users > 5000 || deletes < 1 || deletes > users
                || schedule.scenarios().contains(4) && deletes < 14) {
            throw ApiException.badRequest("Those scenarios cannot run with that mode and number of users");
        }
        var time = LocalTime.parse(schedule.at());
        var next = Instant.now().atZone(ZoneOffset.UTC).with(time).truncatedTo(ChronoUnit.MINUTES).toInstant();
        if (!next.isAfter(Instant.now())) {
            next = next.plus(1, ChronoUnit.DAYS);
        }
        var from = java.sql.Timestamp.from(next);
        String scenarios = schedule.scenarios().stream().distinct().map(String::valueOf)
                .collect(Collectors.joining(","));
        tenant.run(workspace, () -> {
            String kind = jdbc.sql("SELECT kind FROM environment WHERE id = ?").param(environment)
                    .query(String.class).optional().orElseThrow(ApiException::notFound);
            if (!kind.equals("test")) {
                throw ApiException.badRequest("Tests are never run in production");
            }
            jdbc.sql("""
                            INSERT INTO schedule (environment_id, workspace_id, created_by, scenarios, mode, users,
                                                  deletes, next_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                            ON CONFLICT (environment_id) DO UPDATE SET created_by = excluded.created_by,
                                scenarios = excluded.scenarios, mode = excluded.mode, users = excluded.users,
                                deletes = excluded.deletes, next_at = excluded.next_at
                            """)
                    .params(environment, workspace, account.id(), scenarios, schedule.mode(), users, deletes, from)
                    .update();
            workspaces.audit(workspace, account.id(), "schedule.set", scenarios + " at " + schedule.at() + " UTC");
        });
    }

    @DeleteMapping("/environments/{environment}/schedule")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable UUID workspace, @PathVariable UUID environment,
                @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        tenant.run(workspace, () -> {
            if (jdbc.sql("DELETE FROM schedule WHERE environment_id = ?").param(environment).update() == 0) {
                throw ApiException.notFound();
            }
            workspaces.audit(workspace, account.id(), "schedule.remove", environment.toString());
        });
    }

    private record Due(UUID createdBy, String scenarios, String mode, int users, int deletes) {
    }

    /**
     * Queues what has come due. The next time is moved on first, in one statement, so that two servers never queue
     * the same night twice. Nights missed while the server was off are not made up.
     */
    @Scheduled(fixedDelay = 20_000)
    void runDue() {
        var due = jdbc.sql("SELECT environment_id, workspace_id FROM pod_due_schedules()")
                .query((rs, row) -> new UUID[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)})
                .list();
        for (var found : due) {
            var environment = found[0];
            var workspace = found[1];
            var claimed = tenant.in(workspace, () -> jdbc.sql("""
                            UPDATE schedule SET next_at = next_at
                                   + make_interval(days => 1 + floor(extract(epoch FROM now() - next_at) / 86400)::int)
                             WHERE environment_id = ? AND next_at <= now()
                            RETURNING created_by, scenarios, mode, users, deletes
                            """)
                    .param(environment)
                    .query((rs, row) -> new Due(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                            rs.getInt(4), rs.getInt(5)))
                    .optional());
            claimed.ifPresent(schedule -> {
                try {
                    // Whoever set it up must still be allowed to start runs.
                    workspaces.require(workspace, schedule.createdBy(), Role.ENGINEER);
                    for (int scenario : numbers(schedule.scenarios())) {
                        queue.add(workspace, schedule.createdBy(), new RunQueue.NewRun(environment, scenario,
                                schedule.mode(), null, schedule.users(), schedule.deletes(), null));
                    }
                } catch (ResponseStatusException e) {
                    LoggerFactory.getLogger(ScheduleController.class)
                            .warn("A scheduled run was not queued: {}", e.getReason());
                }
            });
        }
    }

    private static List<Integer> numbers(String text) {
        return Arrays.stream(text.split(",")).map(Integer::valueOf).toList();
    }
}
