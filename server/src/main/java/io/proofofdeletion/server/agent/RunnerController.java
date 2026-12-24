package io.proofofdeletion.server.agent;

import java.security.GeneralSecurityException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.Crypto;
import io.proofofdeletion.server.ServerProperties;
import io.proofofdeletion.server.alert.Alerts;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.run.Runs;
import io.proofofdeletion.server.workspace.Workspaces;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What runners call. They only ever call out; the server never connects to them. */
@RestController
@RequestMapping("/api/runner")
class RunnerController {

    record Registration(String token, String publicKey) {
    }

    record Claim(List<String> stores, List<Integer> scenarios) {
    }

    record Sighting(String subject, String store, String state, Instant added) {
    }

    record Watch(List<Sighting> sightings, Integer every, String keep) {
    }

    record SignedJob(String job, String signature) {
    }

    record Lease(UUID leaseToken) {
    }

    record Event(int seq, String type, String store, String message, JsonNode data, Instant at) {
    }

    record Events(UUID leaseToken, List<Event> events) {
    }

    record Example(String subject, String record, String when) {
    }

    record Finding(int rule, String title, String store, int usersAffected, String cause, String fix,
                   List<Example> examples) {
    }

    record Result(UUID leaseToken, String state, List<Finding> findings, JsonNode summary) {
    }

    record Field(String store, String table, String field, String category, String source, double score) {
    }

    record DataMap(List<Field> fields) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Runs runs;
    private final JobSigner signer;
    private final JsonMapper json;
    private final Workspaces workspaces;
    private final ServerProperties properties;

    private final Alerts alerts;

    RunnerController(JdbcClient jdbc, Tenant tenant, Runs runs, JobSigner signer, JsonMapper json,
                     Workspaces workspaces, ServerProperties properties, Alerts alerts) {
        this.alerts = alerts;
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.runs = runs;
        this.signer = signer;
        this.json = json;
        this.workspaces = workspaces;
        this.properties = properties;
    }

    /** Swaps a single-use token for an identity: the runner's public key here, the server's there. */
    @PostMapping("/register")
    Map<String, Object> register(@RequestBody Registration registration) {
        if (registration.token() == null || registration.publicKey() == null) {
            throw ApiException.badRequest("Send the token and a public key");
        }
        try {
            Crypto.publicKey(registration.publicKey());
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw ApiException.badRequest("Not an Ed25519 public key");
        }
        String hash = Crypto.sha256Hex(registration.token());
        var found = jdbc.sql("SELECT runner_id, workspace_id FROM pod_runner_by_registration(?)").param(hash)
                .query((rs, row) -> Map.entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .optional()
                .orElseThrow(() -> ApiException.badRequest("That registration token is unknown, used or expired"));
        tenant.run(found.getValue(), () -> {
            if (jdbc.sql("""
                            UPDATE runner SET public_key = ?, registration_token_hash = NULL,
                                   registration_expires_at = NULL
                             WHERE id = ? AND registration_token_hash = ?
                            """)
                    .params(registration.publicKey(), found.getKey(), hash).update() != 1) {
                throw ApiException.badRequest("That registration token has been used");
            }
            workspaces.audit(found.getValue(), null, "runner.register", found.getKey().toString());
        });
        return Map.of("runnerId", found.getKey(), "serverPublicKey", signer.publicKey(),
                "leaseSeconds", properties.lease().toSeconds());
    }

    /** Gives the runner the oldest queued run of its environment, if nothing else is running there. */
    @PostMapping("/claim")
    ResponseEntity<SignedJob> claim(@AuthenticationPrincipal Runners.Identity runner, @RequestBody Claim claim) {
        try {
            return tenant.in(runner.workspaceId(), () -> {
                String scenarios = claim.scenarios() == null ? "1,2,3,4,5,6,7,8,9,10" : claim.scenarios().stream()
                        .filter(Objects::nonNull).map(String::valueOf).collect(Collectors.joining(","));
                jdbc.sql("UPDATE runner SET last_seen = now(), stores = ?, scenarios = ?, offline_alerted = false "
                                + "WHERE id = ?")
                        .params(String.join(",", claim.stores() == null ? List.of() : claim.stores()), scenarios,
                                runner.runnerId())
                        .update();
                return lease(runner, scenarios);
            });
        } catch (DuplicateKeyException e) {
            return ResponseEntity.noContent().build();   // another runner took this environment first
        }
    }

    private ResponseEntity<SignedJob> lease(Runners.Identity runner, String scenarios) {
        var token = UUID.randomUUID();
        var job = jdbc.sql("""
                        UPDATE run SET state = 'RUNNING', attempt = attempt + 1, lease_token = ?, runner_id = ?,
                               lease_until = now() + make_interval(secs => ?), started_at = now()
                         WHERE id = (SELECT id FROM run q
                                      WHERE q.environment_id = ? AND q.state = 'QUEUED'
                                        AND q.scenario = ANY(string_to_array(?, ',')::int[])
                                        AND NOT EXISTS (SELECT 1 FROM run r WHERE r.environment_id = q.environment_id
                                                                              AND r.state = 'RUNNING')
                                      ORDER BY q.created_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                        RETURNING id, attempt, scenario, mode, seed, users, deletes, disabled_guards
                        """)
                .params(token, runner.runnerId(), (double) properties.lease().toSeconds(), runner.environmentId(),
                        scenarios)
                .query((rs, row) -> {
                    var fields = new LinkedHashMap<String, Object>();
                    fields.put("runId", rs.getObject(1, UUID.class));
                    fields.put("runnerId", runner.runnerId());
                    fields.put("attempt", rs.getInt(2));
                    fields.put("leaseToken", token);
                    fields.put("scenario", rs.getInt(3));
                    fields.put("mode", rs.getString(4));
                    fields.put("seed", rs.getLong(5));
                    fields.put("users", rs.getInt(6));
                    fields.put("deletes", rs.getInt(7));
                    fields.put("disabledGuards", rs.getString(8));
                    fields.put("issuedAt", Instant.now());
                    return json.writeValueAsString(fields);
                })
                .optional();
        return job.map(text -> ResponseEntity.ok(new SignedJob(text, signer.sign(text))))
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/runs/{run}/heartbeat")
    void heartbeat(@AuthenticationPrincipal Runners.Identity runner, @PathVariable UUID run,
                   @RequestBody Lease lease) {
        tenant.run(runner.workspaceId(), () -> {
            renew(runner, run, lease.leaseToken());
            jdbc.sql("UPDATE runner SET last_seen = now() WHERE id = ?").param(runner.runnerId()).update();
        });
    }

    /** Accepts a batch. Sending one again changes nothing, so a runner keeps it until this answers. */
    @PostMapping("/runs/{run}/events")
    void events(@AuthenticationPrincipal Runners.Identity runner, @PathVariable UUID run,
                @RequestBody Events batch) {
        if (batch.events() == null || batch.events().size() > 500) {
            throw ApiException.badRequest("Send up to 500 events at a time");
        }
        tenant.run(runner.workspaceId(), () -> {
            int attempt = renew(runner, run, batch.leaseToken());
            for (var event : batch.events()) {
                runs.addEvent(runner.workspaceId(), run, attempt, event.seq(), event.type(), event.store(),
                        event.message(), event.data() == null ? null : event.data().toString(), event.at());
            }
        });
    }

    @PostMapping("/runs/{run}/result")
    void result(@AuthenticationPrincipal Runners.Identity runner, @PathVariable UUID run,
                @RequestBody Result result) {
        if (!List.of("PASSED", "BROKEN", "INVALID").contains(result.state()) || result.findings() == null) {
            throw ApiException.badRequest("A result is PASSED, BROKEN or INVALID, with its findings");
        }
        tenant.run(runner.workspaceId(), () -> {
            int updated = jdbc.sql("""
                            UPDATE run SET state = ?, result = ?::jsonb, finished_at = now(), lease_until = NULL
                             WHERE id = ? AND lease_token = ? AND runner_id = ? AND state = 'RUNNING'
                            """)
                    .params(result.state(), result.summary() == null ? "{}" : result.summary().toString(), run,
                            result.leaseToken(), runner.runnerId())
                    .update();
            if (updated == 0) {
                // The answer to an earlier, successful send may have been lost.
                boolean already = jdbc.sql("""
                                SELECT EXISTS (SELECT 1 FROM run WHERE id = ? AND lease_token = ?
                                                  AND runner_id = ? AND state = ?)
                                """)
                        .params(run, result.leaseToken(), runner.runnerId(), result.state())
                        .query(Boolean.class).single();
                if (!already) {
                    throw ApiException.conflict("The lease on this run has been lost");
                }
                return;
            }
            for (var finding : result.findings()) {
                jdbc.sql("""
                                INSERT INTO finding (run_id, workspace_id, rule, title, store, users_affected, cause,
                                                     fix, examples)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                                """)
                        .params(run, runner.workspaceId(), finding.rule(), finding.title(), finding.store(),
                                finding.usersAffected(), finding.cause(), finding.fix(),
                                json.writeValueAsString(finding.examples()))
                        .update();
            }
            if (result.state().equals("PASSED") && jdbc.sql("""
                            SELECT coalesce((SELECT b.state = 'BROKEN' FROM run a JOIN run b
                                     ON b.environment_id = a.environment_id AND b.scenario = a.scenario
                                    AND b.mode = a.mode AND b.number < a.number AND b.state IN ('PASSED', 'BROKEN')
                              WHERE a.id = ? ORDER BY b.number DESC LIMIT 1), false)
                            """)
                    .param(run).query(Boolean.class).single()) {
                alerts.queue(runner.workspaceId(), Map.of("kind", "run-recovered", "runId", run, "environmentId",
                        runner.environmentId(), "text", "Proof of deletion: a test that was failing now passes"));
            }
            if (result.state().equals("BROKEN")) {
                var rules = result.findings().stream().map(Finding::title).distinct().toList();
                alerts.queue(runner.workspaceId(), Map.of("kind", "run-broken", "runId", run, "environmentId",
                        runner.environmentId(), "rulesBroken", rules,
                        "text", "Proof of deletion: a test run broke a rule: " + String.join(", ", rules)));
            }
        });
    }

    /**
     * What watch mode found. A user found again raises one alert per store, when the state changes and not at every
     * look.
     */
    @PostMapping("/watch")
    void watch(@AuthenticationPrincipal Runners.Identity runner, @RequestBody Watch watch) {
        if (watch.sightings() == null || watch.sightings().size() > 500 || !watch.sightings().stream().allMatch(
                s -> s.subject() != null && s.subject().matches("[0-9a-f]{8,64}") && named(s.store())
                        && List.of("GONE", "RETURNED", "UNKNOWN").contains(s.state()))) {
            throw ApiException.badRequest("Send up to 500 sightings, each a hash, a store and a state");
        }
        if (watch.every() != null && (watch.every() < 0 || watch.every() > 31_536_000)
                || watch.keep() != null && !watch.keep().matches("[0-9]{1,4}[dh]")) {
            throw ApiException.badRequest("every is in seconds, keep such as 30d");
        }
        tenant.run(runner.workspaceId(), () -> {
            jdbc.sql("UPDATE environment SET watch_every = coalesce(?, watch_every), "
                            + "watch_keep = coalesce(?, watch_keep) WHERE id = ?")
                    .params(watch.every(), watch.keep(), runner.environmentId()).update();
            var returned = new ArrayList<Map<String, String>>();
            for (var sighting : watch.sightings()) {
                boolean before = jdbc.sql("""
                                SELECT EXISTS (SELECT 1 FROM watch_result WHERE environment_id = ?
                                                  AND subject_hash = ? AND store = ? AND state = 'RETURNED')
                                """)
                        .params(runner.environmentId(), sighting.subject(), sighting.store())
                        .query(Boolean.class).single();
                jdbc.sql("""
                                INSERT INTO watch_result (environment_id, workspace_id, subject_hash, store, state,
                                                          checked_at, returned_at, added_at)
                                VALUES (?, ?, ?, ?, ?, now(), CASE WHEN ? = 'RETURNED' THEN now() END, ?)
                                ON CONFLICT (environment_id, subject_hash, store) DO UPDATE
                                   -- A store that could not be read does not clear an earlier finding.
                                   SET state = CASE WHEN excluded.state = 'UNKNOWN' AND watch_result.state = 'RETURNED'
                                                    THEN 'RETURNED' ELSE excluded.state END,
                                       checked_at = now(),
                                       added_at = coalesce(excluded.added_at, watch_result.added_at),
                                       returned_at = coalesce(watch_result.returned_at, excluded.returned_at)
                                """)
                        .params(runner.environmentId(), runner.workspaceId(), sighting.subject(), sighting.store(),
                                sighting.state(), sighting.state(),
                                sighting.added() == null ? null : Timestamp.from(sighting.added()))
                        .update();
                if (sighting.state().equals("RETURNED") && !before) {
                    returned.add(Map.of("subject", sighting.subject(), "store", sighting.store()));
                }
            }
            if (!returned.isEmpty()) {
                alerts.queue(runner.workspaceId(), Map.of("kind", "user-returned", "environmentId",
                        runner.environmentId(), "found", returned, "text", "Proof of deletion: erased users were "
                                + "found again in " + returned.stream().map(found -> found.get("store")).distinct()
                                .collect(Collectors.joining(", "))));
            }
        });
    }

    /**
     * The mapping assistant's suggestions for the runner's environment. They replace earlier suggestions; what a
     * person has already decided stays decided.
     */
    @PostMapping("/data-map")
    void dataMap(@AuthenticationPrincipal Runners.Identity runner, @RequestBody DataMap map) {
        if (map.fields() == null || map.fields().size() > 5000 || !map.fields().stream().allMatch(
                f -> named(f.store()) && named(f.table()) && named(f.field()) && f.category() != null
                        && f.category().length() <= 40 && ("rules".equals(f.source()) || "model".equals(f.source())))) {
            throw ApiException.badRequest("Send up to 5000 fields, each with its store, table, name and source");
        }
        tenant.run(runner.workspaceId(), () -> {
            jdbc.sql("DELETE FROM data_map WHERE environment_id = ? AND status = 'suggested'")
                    .param(runner.environmentId()).update();
            for (var field : map.fields()) {
                jdbc.sql("""
                                INSERT INTO data_map (environment_id, workspace_id, store, type, field, category,
                                                      source, score)
                                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                                ON CONFLICT (environment_id, store, type, field) DO NOTHING
                                """)
                        .params(runner.environmentId(), runner.workspaceId(), field.store(), field.table(),
                                field.field(), field.category(), field.source(), field.score())
                        .update();
            }
        });
    }

    private static boolean named(String name) {
        return name != null && !name.isBlank() && name.length() <= 500;
    }

    /** @return the attempt the lease belongs to */
    private int renew(Runners.Identity runner, UUID run, UUID token) {
        return jdbc.sql("""
                        UPDATE run SET lease_until = now() + make_interval(secs => ?)
                         WHERE id = ? AND lease_token = ? AND runner_id = ? AND state = 'RUNNING'
                        RETURNING attempt
                        """)
                .params((double) properties.lease().toSeconds(), run, token, runner.runnerId())
                .query(Integer.class).optional()
                .orElseThrow(() -> ApiException.conflict("The lease on this run has been lost"));
    }
}
