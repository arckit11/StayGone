package io.proofofdeletion.server.run;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

    record Detail(Runs.Run run, List<Runs.Finding> findings, String app, String environment) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final Runs runs;
    private final ExecutorService streams = Executors.newVirtualThreadPerTaskExecutor();

    private final RunQueue queue;

    RunController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, Runs runs, RunQueue queue) {
        this.queue = queue;
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.runs = runs;
    }

    @GetMapping("/scenarios")
    List<RunQueue.Scenario> scenarios() {
        return RunQueue.SCENARIOS;
    }

    /** Puts a run in the queue for the environment's runner to collect. */
    @PostMapping("/workspaces/{workspace}/runs")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> create(@PathVariable UUID workspace, @AuthenticationPrincipal Account account,
                             @RequestBody RunQueue.NewRun request) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        return Map.of("id", queue.add(workspace, account.id(), request));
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
        return tenant.in(workspace, () -> {
            var found = runs.find(run).orElseThrow(ApiException::notFound);
            var names = jdbc.sql("SELECT a.name, e.name FROM environment e JOIN app a ON a.id = e.app_id "
                            + "WHERE e.id = ?")
                    .param(found.environmentId())
                    .query((rs, row) -> new String[] {rs.getString(1), rs.getString(2)}).single();
            return new Detail(found, runs.findings(run), names[0], names[1]);
        });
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
