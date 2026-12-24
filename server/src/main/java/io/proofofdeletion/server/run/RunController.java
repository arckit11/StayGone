package io.proofofdeletion.server.run;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.workspace.Role;
import io.proofofdeletion.server.workspace.Workspaces;
import jakarta.annotation.PreDestroy;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
class RunController {

    /** The built-in scenarios. A job can name nothing else. */
    record Scenario(int number, String title, String rule) {
    }

    private static final List<Scenario> SCENARIOS = List.of(
            new Scenario(1, "A delayed \"ticket created\" event arrives after deletion", "Gone stays gone"),
            new Scenario(2, "A Kafka consumer is reset and replays old events", "Gone stays gone"),
            new Scenario(3, "A slow reader refills the cache after it was cleared", "Gone stays gone"),
            new Scenario(4, "The engine is killed after each workflow step", "Complete means gone; it finishes"),
            new Scenario(5, "Qdrant applies a delete but the reply is lost", "It finishes"),
            new Scenario(6, "Qdrant is unreachable during deletion", "Complete means gone"),
            new Scenario(7, "A dead-letter event is retried a day later", "Complete means gone; gone stays gone"),
            new Scenario(8, "A backup taken before the deletion is restored", "Gone stays gone"),
            new Scenario(9, "Embeddings are copied to a new model's collection during deletion", "Gone stays gone"),
            new Scenario(10, "A legal hold arrives halfway through a deletion", "Holds are respected"));

    private static final Set<String> MODES = Set.of("normal", "retrying", "guarded");
    private static final Set<String> GUARDS = Set.of("ledger-filter", "write-then-check", "key-destroy",
            "second-sweep", "cancel-queued", "restore-gate", "hold-recheck");

    record NewRun(UUID environmentId, int scenario, String mode, Long seed, Integer users, Integer deletes,
                  String disabledGuards) {
    }

    record Detail(Runs.Run run, List<Runs.Finding> findings) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final Runs runs;
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    RunController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, Runs runs) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.runs = runs;
    }

    @GetMapping("/scenarios")
    List<Scenario> scenarios() {
        return SCENARIOS;
    }

    /** Puts a run in the queue for the environment's runner to collect. */
    @PostMapping("/workspaces/{workspace}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> create(@PathVariable UUID workspace, @AuthenticationPrincipal Account account,
                             @RequestBody NewRun request) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        int users = request.users() == null ? 500 : request.users();
        int deletes = request.deletes() == null ? 50 : request.deletes();
        long seed = request.seed() == null ? 1 : request.seed();
        String guards = request.disabledGuards() == null ? "" : request.disabledGuards().strip();
        if (request.environmentId() == null || SCENARIOS.stream().noneMatch(s -> s.number() == request.scenario())
                || !MODES.contains(request.mode())) {
            throw ApiException.badRequest("Name an environment, a scenario from 1 to 10 and a mode");
        }
        if (users < 1 || users > 5000 || deletes < 1 || deletes > users) {
            throw ApiException.badRequest("Use 1 to 5000 users and delete no more than you create");
        }
        if (request.scenario() == 4 && deletes < 14) {
            throw ApiException.badRequest("Scenario 4 needs at least 14 deletions, one for each workflow step");
        }
        if (!guards.isEmpty() && !GUARDS.containsAll(Arrays.asList(guards.split(",")))) {
            throw ApiException.badRequest("Unknown guard");
        }
        var id = UUID.randomUUID();
        tenant.run(workspace, () -> {
            String kind = jdbc.sql("SELECT kind FROM environment WHERE id = ?").param(request.environmentId())
                    .query(String.class).optional().orElseThrow(ApiException::notFound);
            if (!kind.equals("test")) {
                throw ApiException.badRequest("Faults are never injected into production, "
                        + "which allows only watch mode (release 0.4)");
            }
            jdbc.sql("SELECT pod_ensure_event_partition(now())").query((rs, row) -> "").single();
            jdbc.sql("""
                            INSERT INTO run (id, workspace_id, environment_id, created_by, scenario, mode, seed,
                                             users, deletes, disabled_guards, state)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED')
                            """)
                    .params(id, workspace, request.environmentId(), account.id(), request.scenario(), request.mode(),
                            seed, users, deletes, guards)
                    .update();
            workspaces.audit(workspace, account.id(), "run.create",
                    "scenario " + request.scenario() + " " + request.mode());
        });
        return Map.of("id", id);
    }

    @GetMapping("/workspaces/{workspace}/runs")
    List<Runs.Run> list(@PathVariable UUID workspace, @AuthenticationPrincipal Account account,
                        @RequestParam(value = "environment", required = false) UUID environment) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> runs.latest(Optional.ofNullable(environment)));
    }

    @GetMapping("/workspaces/{workspace}/runs/{run}")
    Detail get(@PathVariable UUID workspace, @PathVariable UUID run, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace,
                () -> new Detail(runs.find(run).orElseThrow(ApiException::notFound), runs.findings(run)));
    }

    /** A queued run is dropped; a running one loses its lease, and its runner stops at the next heartbeat. */
    @PostMapping("/workspaces/{workspace}/runs/{run}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void cancel(@PathVariable UUID workspace, @PathVariable UUID run, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        tenant.run(workspace, () -> {
            if (jdbc.sql("""
                            UPDATE run SET state = 'CANCELLED', lease_token = NULL, finished_at = now()
                             WHERE id = ? AND state IN ('QUEUED', 'RUNNING')
                            """)
                    .param(run).update() == 0) {
                runs.find(run).orElseThrow(ApiException::notFound);
                throw ApiException.conflict("That run has already finished");
            }
            workspaces.audit(workspace, account.id(), "run.cancel", run.toString());
        });
    }

    @GetMapping("/workspaces/{workspace}/runs/{run}/events")
    List<Runs.Event> events(@PathVariable UUID workspace, @PathVariable UUID run,
                            @AuthenticationPrincipal Account account,
                            @RequestParam(value = "after", defaultValue = "0") long after) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> {
            runs.find(run).orElseThrow(ApiException::notFound);
            return runs.eventsAfter(run, after);
        });
    }

    /**
     * The history and then whatever follows, as server-sent events. A browser that reconnects says which event it
     * saw last and misses nothing.
     */
    @GetMapping(path = "/workspaces/{workspace}/runs/{run}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter stream(@PathVariable UUID workspace, @PathVariable UUID run, @AuthenticationPrincipal Account account,
                      @RequestHeader(value = "Last-Event-ID", required = false) Long lastSeen) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        tenant.in(workspace, () -> runs.find(run).orElseThrow(ApiException::notFound));
        var emitter = new SseEmitter(Duration.ofMinutes(10).toMillis());
        long from = lastSeen == null ? 0 : lastSeen;
        streams.submit(() -> follow(emitter, workspace, run, account.id(), from));
        return emitter;
    }

    private void follow(SseEmitter emitter, UUID workspace, UUID run, UUID account, long after) {
        Instant end = Instant.now().plus(Duration.ofMinutes(10));
        long last = after;
        String state = "";
        try {
            while (Instant.now().isBefore(end)) {
                workspaces.require(workspace, account, Role.AUDITOR);   // removed members stop receiving
                // The state first: if the run has finished, every event it has is already there to be read.
                var now = tenant.in(workspace, () -> runs.find(run).orElseThrow(ApiException::notFound));
                long from = last;
                var events = tenant.in(workspace, () -> runs.eventsAfter(run, from));
                for (var event : events) {
                    emitter.send(SseEmitter.event().id(Long.toString(event.id())).name("run-event").data(event));
                    last = event.id();
                }
                String current = now.state() + " " + now.attempt();
                if (!current.equals(state)) {
                    emitter.send(SseEmitter.event().name("state").data(now));
                    state = current;
                }
                if (now.finished() && events.size() < 1000) {
                    emitter.send(SseEmitter.event().name("end").data("finished"));
                    break;
                }
                Thread.sleep(500);
            }
            emitter.complete();
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e);   // the browser went away
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (RuntimeException e) {
            emitter.completeWithError(e);
        }
    }

    @PreDestroy
    void close() {
        streams.shutdownNow();
    }
}
