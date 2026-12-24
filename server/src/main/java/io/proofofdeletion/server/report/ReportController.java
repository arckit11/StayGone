package io.proofofdeletion.server.report;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.run.RunQueue;
import io.proofofdeletion.server.run.Runs;
import io.proofofdeletion.server.workspace.Role;
import io.proofofdeletion.server.workspace.Workspaces;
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
import tools.jackson.databind.json.JsonMapper;

/**
 * Signed reports of finished runs: what was checked, what was found, what was kept and what was not covered. Anyone
 * can check a report's signature without an account.
 */
@RestController
@RequestMapping("/api")
class ReportController {

    record Summary(UUID id, UUID runId, int scenario, String mode, String state, Instant createdAt, String app,
                   int runNumber) {
    }

    /** The exact text that was signed, with its signature and the key to check it with. */
    record Signed(String report, String signature, String publicKey) {
    }

    record Check(String report, String signature) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final Runs runs;
    private final ReportSigner signer;
    private final JsonMapper json;

    ReportController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, Runs runs, ReportSigner signer,
                     JsonMapper json) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.runs = runs;
        this.signer = signer;
        this.json = json;
    }

    @PostMapping("/workspaces/{workspace}/runs/{run}/report")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> create(@PathVariable UUID workspace, @PathVariable UUID run,
                             @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.ENGINEER);
        var id = UUID.randomUUID();
        tenant.run(workspace, () -> {
            var found = runs.find(run).orElseThrow(ApiException::notFound);
            if (!List.of("PASSED", "BROKEN", "INVALID").contains(found.state())) {
                throw ApiException.conflict("Only a finished run has a report");
            }
            String body = json.writeValueAsString(describe(found, runs.findings(run)));
            jdbc.sql("INSERT INTO report (id, workspace_id, run_id, body, signature, created_by) "
                            + "VALUES (?, ?, ?, ?, ?, ?)")
                    .params(id, workspace, run, body, signer.sign(body), account.id())
                    .update();
            workspaces.audit(workspace, account.id(), "report.create", run.toString());
        });
        return Map.of("id", id);
    }

    private Map<String, Object> describe(Runs.Run run, List<Runs.Finding> findings) {
        var names = jdbc.sql("""
                        SELECT a.name, e.name FROM environment e JOIN app a ON a.id = e.app_id WHERE e.id = ?
                        """)
                .param(run.environmentId())
                .query((rs, row) -> new String[] {rs.getString(1), rs.getString(2)}).single();
        var scenario = RunQueue.SCENARIOS.stream().filter(s -> s.number() == run.scenario()).findFirst()
                .orElseThrow();
        var result = run.result();
        var report = new LinkedHashMap<String, Object>();
        report.put("format", "pod-report-1");
        report.put("generatedAt", Instant.now().toString());
        report.put("app", names[0]);
        report.put("environment", names[1]);
        report.put("runId", run.id().toString());
        report.put("runNumber", run.number());
        report.put("outcome", run.state());
        report.put("startedAt", String.valueOf(run.startedAt()));
        report.put("finishedAt", String.valueOf(run.finishedAt()));

        var checked = new LinkedHashMap<String, Object>();
        checked.put("scenario", run.scenario() + ". " + scenario.title());
        checked.put("mode", run.mode());
        checked.put("guardsSwitchedOff", run.disabledGuards());
        checked.put("seed", run.seed());
        checked.put("fakeUsers", run.users());
        checked.put("erased", run.deletes());
        checked.put("stores", result == null ? null : result.get("stores"));
        checked.put("window", "during the run and 3 seconds after it");
        report.put("checked", checked);

        var numbers = new LinkedHashMap<String, Object>();
        if (result != null) {
            for (String name : List.of("cameBack", "leftBehind", "keptInLog", "unfinished", "heldAndLost",
                    "invalidReason")) {
                numbers.put(name, result.get(name));
            }
        }
        report.put("results", numbers);
        report.put("findings", findings.stream().map(f -> Map.of("rule", f.rule(), "title", f.title(), "store",
                f.store(), "usersAffected", f.usersAffected(), "likelyCause", f.cause())).toList());

        var kept = new ArrayList<String>();
        if (result != null && result.path("keptInBackup").asInt() > 0) {
            kept.add("The backup taken for the run still holds " + result.path("keptInBackup").asInt()
                    + " of the erased users; a backup is not rewritten.");
        }
        if (result != null && result.path("held").asInt() > 0) {
            kept.add(result.path("held").asInt() + " users were under a legal hold, and their data was to be kept.");
        }
        if (result != null && result.path("keptInLog").asInt() > 0) {
            kept.add("Events of " + result.path("keptInLog").asInt()
                    + " erased users could still be read from the event log.");
        }
        report.put("kept", kept);
        report.put("notCovered", List.of(
                "Stores not named as checked, and copies outside the app's stores.",
                "Faults other than the scenario named, and any time after the window.",
                "Real users: the run used fake ones.",
                "This is a record of one test, not a legal certificate or a claim of compliance.",
                "The server signs what the runner reported to it. The signature shows the report has not been "
                        + "altered since, not that the runner or the app behaved honestly."));
        return report;
    }

    @GetMapping("/workspaces/{workspace}/reports")
    List<Summary> list(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT p.id, p.run_id, r.scenario, r.mode, r.state, p.created_at, a.name, r.number
                          FROM report p JOIN run r ON r.id = p.run_id
                          JOIN environment e ON e.id = r.environment_id JOIN app a ON a.id = e.app_id
                         ORDER BY p.created_at DESC LIMIT 100
                        """)
                .query((rs, row) -> new Summary(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getInt(3), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant(),
                        rs.getString(7), rs.getInt(8)))
                .list());
    }

    @GetMapping("/workspaces/{workspace}/reports/{report}")
    Signed get(@PathVariable UUID workspace, @PathVariable UUID report, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        String publicKey = signer.publicKey();
        return tenant.in(workspace, () -> jdbc.sql("SELECT body, signature FROM report WHERE id = ?").param(report)
                .query((rs, row) -> new Signed(rs.getString(1), rs.getString(2), publicKey))
                .optional().orElseThrow(ApiException::notFound));
    }

    @GetMapping("/public/key")
    Map<String, String> key() {
        return Map.of("publicKey", signer.publicKey());
    }

    /** True only if this server signed exactly this text. */
    @PostMapping("/public/verify")
    Map<String, Boolean> verify(@RequestBody Check check) {
        if (check.report() == null || check.signature() == null || check.report().length() > 1_000_000) {
            throw ApiException.badRequest("Send the report's text and its signature");
        }
        return Map.of("valid", signer.verify(check.report(), check.signature()));
    }
}
