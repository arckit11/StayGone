package io.proofofdeletion.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import com.sun.net.httpserver.HttpServer;
import io.proofofdeletion.server.run.LeaseSweeper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The server over real HTTP and a real PostgreSQL. It connects as the application role, not the container's
 * superuser, because only then does row-level security apply.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"pod.lease=3s", "pod.local-alerts=true"})
class PlatformTest {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    static {
        POSTGRES.start();   // removed by Testcontainers when the JVM exits
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
    }

    @LocalServerPort
    int port;

    @Autowired
    LeaseSweeper sweeper;

    @Test
    void oneWorkspaceCannotReachAnothers() throws Exception {
        var ann = signUp("Ann's");
        var bob = signUp("Bob's");
        String environment = ann.testEnvironment("tickets");
        String run = ann.queueRun(environment);
        String annsApp = ann.get(ann.base() + "/apps").json().get(0).path("id").asString();

        // Ann's workspace does not exist, as far as Bob can tell.
        for (String path : List.of("/apps", "/runs", "/members", "/runs/" + run, "/runs/" + run + "/events",
                "/runs/" + run + "/stream")) {
            assertThat(bob.get("/api/workspaces/" + ann.workspace + path).status()).as(path).isEqualTo(404);
        }
        // Nor can he reach her things through his own.
        assertThat(bob.get(bob.base() + "/runs/" + run).status()).isEqualTo(404);
        assertThat(bob.get(bob.base() + "/runs/" + run + "/events").status()).isEqualTo(404);
        assertThat(bob.get(bob.base() + "/runs/" + run + "/stream").status()).isEqualTo(404);
        assertThat(bob.post(bob.base() + "/runs/" + run + "/cancel", Map.of()).status()).isEqualTo(404);
        assertThat(bob.post(bob.base() + "/apps/" + annsApp + "/environments",
                Map.of("name", "theirs", "kind", "test")).status()).isEqualTo(404);
        assertThat(bob.post(bob.base() + "/environments/" + environment + "/runners",
                Map.of("name", "spy")).status()).isEqualTo(404);
        assertThat(bob.post(bob.base() + "/runs", Map.of("environmentId", environment, "scenario", 1,
                "mode", "guarded")).status()).isEqualTo(404);
        assertThat(bob.get(bob.base() + "/apps").json().size()).isZero();
        assertThat(bob.get(bob.base() + "/runs").json().size()).isZero();
        assertThat(ann.get(ann.base() + "/runs/" + run).json().path("run").path("state").asString())
                .isEqualTo("QUEUED");
    }

    /** The same, with the API out of the way: what the database itself lets the application's role see. */
    @Test
    void theDatabaseEnforcesIsolationByItself() throws Exception {
        var ann = signUp("Ann's");
        var bob = signUp("Bob's");
        ann.queueRun(ann.testEnvironment("billing"));

        try (var single = appRole()) {
            var jdbc = JdbcClient.create(single.source);
            for (String table : List.of("workspace", "member", "app", "environment", "runner", "run", "run_event",
                    "finding", "audit_log", "data_map", "watch_result", "alert_channel", "alert", "ci_token", "report",
                    "schedule")) {
                assertThat(count(jdbc, table)).as(table + " with no workspace set").isZero();
            }
            jdbc.sql("SELECT set_config('pod.workspace', ?, false)").param(bob.workspace).query(String.class).single();
            assertThat(count(jdbc, "app")).isZero();
            assertThat(count(jdbc, "run")).isZero();
            jdbc.sql("SELECT set_config('pod.workspace', ?, false)").param(ann.workspace).query(String.class).single();
            assertThat(count(jdbc, "app")).isEqualTo(1);
            assertThat(count(jdbc, "run")).isEqualTo(1);

            // Bob may not write into Ann's workspace either.
            jdbc.sql("SELECT set_config('pod.workspace', ?, false)").param(bob.workspace).query(String.class).single();
            assertThatThrownBy(() -> jdbc
                    .sql("INSERT INTO app (id, workspace_id, name) VALUES (?, ?::uuid, 'intruder')")
                    .params(UUID.randomUUID(), ann.workspace).update())
                    .hasMessageContaining("row-level security");
            // Nor read a history partition around the policy on its parent.
            String partition = JdbcClient.create(owner()).sql("""
                    SELECT inhrelid::regclass::text FROM pg_inherits WHERE inhparent = 'run_event'::regclass LIMIT 1
                    """).query(String.class).single();
            assertThatThrownBy(() -> count(jdbc, partition)).hasMessageContaining("permission denied");
        }
    }

    @Test
    void everyTableWithAWorkspaceHasRowLevelSecurity() {
        var unprotected = JdbcClient.create(owner()).sql("""
                        SELECT c.relname FROM pg_class c
                          JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'workspace_id'
                         WHERE c.relkind IN ('r', 'p') AND NOT c.relispartition AND NOT c.relrowsecurity
                        """)
                .query(String.class).list();

        assertThat(unprotected).isEmpty();
    }

    @Test
    void rolesLimitWhatAMemberMayDo() throws Exception {
        var owner = signUp("Shared");
        var other = signUp("Own");
        String environment = owner.testEnvironment("search");
        assertThat(owner.post(owner.base() + "/members", Map.of("email", other.email, "role", "AUDITOR")).status())
                .isEqualTo(201);

        assertThat(other.get(owner.base() + "/apps").status()).isEqualTo(200);
        assertThat(other.post(owner.base() + "/apps", Map.of("name", "nope")).status()).isEqualTo(403);
        assertThat(other.post(owner.base() + "/runs",
                Map.of("environmentId", environment, "scenario", 1, "mode", "guarded")).status()).isEqualTo(403);
        assertThat(other.post(owner.base() + "/members",
                Map.of("email", other.email, "role", "OWNER")).status()).isEqualTo(403);
    }

    @Test
    void productionAllowsNoFaultRuns() throws Exception {
        var ann = signUp("Ann's");
        String app = ann.post(ann.base() + "/apps", Map.of("name", "live")).json().path("id").asString();
        String production = ann.post(ann.base() + "/apps/" + app + "/environments",
                Map.of("name", "prod", "kind", "production")).json().path("id").asString();

        var refused = ann.post(ann.base() + "/runs",
                Map.of("environmentId", production, "scenario", 1, "mode", "guarded"));

        assertThat(refused.status()).isEqualTo(400);
    }

    @Test
    void signingInIsRequiredAndCrossSiteRequestsAreRefused() throws Exception {
        var ann = signUp("Ann's");

        assertThat(new Person().get(ann.base() + "/apps").status()).isEqualTo(401);
        assertThat(ann.send("POST", ann.base() + "/apps", Map.of("name", "x"), false).status()).isEqualTo(403);
    }

    /** A runner's whole life: register, claim a signed job, report, lose the lease, and be refused. */
    @Test
    void runnersAreAuthenticatedAndTheirLeasesExpire() throws Exception {
        var ann = signUp("Ann's");
        String environment = ann.testEnvironment("orders");
        String token = ann.post(ann.base() + "/environments/" + environment + "/runners", Map.of("name", "r1"))
                .json().path("registrationToken").asString();
        var runner = new Runner(token);
        assertThat(new Person().post("/api/runner/register",
                Map.of("token", token, "publicKey", runner.publicKey())).status()).as("token reuse").isEqualTo(400);
        assertThat(runner.impostor().call("/api/runner/claim", Map.of("stores", List.of())).status()).isEqualTo(401);

        String run = ann.queueRun(environment);
        ann.queueRun(environment);
        var claimed = runner.call("/api/runner/claim", Map.of("stores", List.of("postgres", "redis")));
        assertThat(claimed.status()).isEqualTo(200);
        String job = claimed.json().path("job").asString();
        assertThat(Crypto.verify(runner.serverPublicKey, job.getBytes(StandardCharsets.UTF_8),
                claimed.json().path("signature").asString())).as("job signature").isTrue();
        var lease = JSON.readTree(job);
        assertThat(lease.path("runId").asString()).isEqualTo(run);
        assertThat(runner.call("/api/runner/claim", Map.of("stores", List.of())).status())
                .as("one run at a time per environment").isEqualTo(204);

        var batch = Map.of("leaseToken", lease.path("leaseToken").asString(), "events", List.of(
                Map.of("seq", 1, "type", "PHASE", "message", "started", "at", Instant.now().toString())));
        assertThat(runner.call("/api/runner/runs/" + run + "/events", batch).status()).isEqualTo(200);
        assertThat(runner.call("/api/runner/runs/" + run + "/events", batch).status()).isEqualTo(200);
        assertThat(ann.get(ann.base() + "/runs/" + run + "/events").json().size()).as("sent twice, kept once")
                .isEqualTo(1);

        Thread.sleep(3500);   // past the lease, with no heartbeat
        sweeper.sweep();

        var detail = ann.get(ann.base() + "/runs/" + run).json().path("run");
        assertThat(detail.path("state").asString()).isEqualTo("QUEUED");
        assertThat(ann.get(ann.base() + "/runs/" + run + "/events").json().get(1).path("type").asString())
                .isEqualTo("INTERRUPTED");
        var stale = Map.of("leaseToken", lease.path("leaseToken").asString());
        assertThat(runner.call("/api/runner/runs/" + run + "/heartbeat", stale).status()).isEqualTo(409);
        assertThat(runner.call("/api/runner/runs/" + run + "/events", batch).status()).isEqualTo(409);

        // Claimed again: the same run, a new lease, and a result that may safely be sent twice.
        var again = JSON.readTree(runner.call("/api/runner/claim", Map.of("stores", List.of())).json()
                .path("job").asString());
        assertThat(again.path("runId").asString()).isEqualTo(run);
        assertThat(again.path("attempt").asInt()).isEqualTo(2);
        var result = Map.of("leaseToken", again.path("leaseToken").asString(), "state", "BROKEN",
                "summary", Map.of("cameBack", 3), "findings", List.of(Map.of("rule", 2, "title", "Gone stays gone",
                        "store", "qdrant", "usersAffected", 3, "cause", "c", "fix", "f", "examples", List.of())));
        assertThat(runner.call("/api/runner/runs/" + run + "/result", result).status()).isEqualTo(200);
        assertThat(runner.call("/api/runner/runs/" + run + "/result", result).status()).isEqualTo(200);
        var finished = ann.get(ann.base() + "/runs/" + run).json();
        assertThat(finished.path("run").path("state").asString()).isEqualTo("BROKEN");
        assertThat(finished.path("findings").size()).isEqualTo(1);
        // The live stream of a finished run replays its history and then ends.
        assertThat(ann.get(ann.base() + "/runs/" + run + "/stream").body()).contains("INTERRUPTED", "event:end");
    }

    /** A runner suggests; a person decides; a later suggestion does not undo the decision. */
    @Test
    void theDataMapIsSuggestedByARunnerAndDecidedByAPerson() throws Exception {
        var ann = signUp("Ann's");
        var bob = signUp("Bob's");
        var reader = signUp("Reader's");
        String environment = ann.testEnvironment("support");
        ann.post(ann.base() + "/members", Map.of("email", reader.email, "role", "AUDITOR"));
        var runner = new Runner(ann.post(ann.base() + "/environments/" + environment + "/runners",
                Map.of("name", "r1")).json().path("registrationToken").asString());
        var email = Map.of("store", "postgres", "table", "users", "field", "email", "category", "email",
                "source", "rules", "score", 1.0);
        var name = Map.of("store", "postgres", "table", "users", "field", "name", "category", "name",
                "source", "rules", "score", 1.0);
        String map = ann.base() + "/environments/" + environment + "/data-map";

        assertThat(runner.call("/api/runner/data-map", Map.of("fields", List.of(email, name))).status())
                .isEqualTo(200);

        assertThat(ann.get(map).json().size()).isEqualTo(2);
        var decision = Map.of("store", "postgres", "type", "users", "field", "email", "status", "confirmed");
        assertThat(reader.get(map).status()).isEqualTo(200);
        assertThat(reader.post(map, decision).status()).as("auditors only read").isEqualTo(403);
        assertThat(bob.get(map).status()).isEqualTo(404);
        assertThat(bob.get(bob.base() + "/environments/" + environment + "/data-map").json().size()).isZero();
        assertThat(bob.post(bob.base() + "/environments/" + environment + "/data-map", decision).status())
                .isEqualTo(404);
        assertThat(ann.post(map, decision).status()).isEqualTo(204);

        // Sent again without the name: the unconfirmed suggestion goes, the confirmed field stays as decided.
        assertThat(runner.call("/api/runner/data-map", Map.of("fields", List.of(email))).status()).isEqualTo(200);
        var after = ann.get(map).json();
        assertThat(after.size()).isEqualTo(1);
        assertThat(after.get(0).path("status").asString()).isEqualTo("confirmed");
    }

    /** A connected app's runner is given only the scenarios it says it has, and the built-in one only its own. */
    @Test
    void aRunnerIsGivenOnlyTheScenariosItOffers() throws Exception {
        var ann = signUp("Ann's");
        String environment = ann.testEnvironment("newsletter");
        var runner = runner(ann, environment);

        assertThat(ann.post(ann.base() + "/runs", Map.of("environmentId", environment, "scenario", 101,
                "mode", "guarded")).status()).as("a connected app has no guards").isEqualTo(400);
        String run = ann.post(ann.base() + "/runs", Map.of("environmentId", environment, "scenario", 101)).json()
                .path("id").asString();

        assertThat(runner.call("/api/runner/claim", Map.of("stores", List.of("postgres"))).status())
                .as("the built-in runner").isEqualTo(204);
        var claimed = runner.call("/api/runner/claim",
                Map.of("stores", List.of("postgres"), "scenarios", List.of(101, 102)));
        assertThat(claimed.status()).isEqualTo(200);
        var job = JSON.readTree(claimed.json().path("job").asString());
        assertThat(job.path("runId").asString()).isEqualTo(run);
        assertThat(job.path("mode").asString()).isEqualTo("connected");
        var offered = ann.get(ann.base() + "/apps").json().get(0).path("environments").get(0).path("runners")
                .get(0).path("scenarios");
        assertThat(offered.toString()).isEqualTo("[101,102]");
    }

    /** A user who comes back is reported once, by hash, to the dashboard and to the webhook. */
    @Test
    void aReturnedUserRaisesOneAlert() throws Exception {
        var received = new LinkedBlockingQueue<String>();
        var webhook = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webhook.createContext("/", exchange -> {
            received.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        webhook.start();
        try {
            var ann = signUp("Ann's");
            var bob = signUp("Bob's");
            String environment = ann.testEnvironment("shop");
            var runner = runner(ann, environment);
            String channels = ann.base() + "/alert-channels";
            assertThat(ann.post(channels, Map.of("url", "http://169.254.169.254/latest")).status())
                    .as("a cloud machine's metadata").isEqualTo(400);
            assertThat(ann.post(channels, Map.of("url", "file:///etc/passwd")).status()).isEqualTo(400);
            assertThat(bob.get(channels).status()).isEqualTo(404);
            assertThat(ann.post(channels,
                    Map.of("url", "http://127.0.0.1:" + webhook.getAddress().getPort() + "/hook")).status())
                    .isEqualTo(201);

            var back = Map.of("sightings", List.of(
                    Map.of("subject", "0123456789abcdef", "store", "postgres", "state", "RETURNED"),
                    Map.of("subject", "fedcba9876543210", "store", "postgres", "state", "GONE")));
            assertThat(runner.call("/api/runner/watch", back).status()).isEqualTo(200);
            assertThat(runner.call("/api/runner/watch", back).status()).isEqualTo(200);
            assertThat(runner.call("/api/runner/watch", Map.of("sightings", List.of(
                    Map.of("subject", "a@example.test", "store", "postgres", "state", "GONE")))).status())
                    .as("only hashes are accepted").isEqualTo(400);

            var alert = JSON.readTree(received.poll(10, TimeUnit.SECONDS));
            assertThat(alert.path("kind").asString()).isEqualTo("user-returned");
            assertThat(alert.path("found").size()).isEqualTo(1);
            assertThat(received.poll(3, TimeUnit.SECONDS)).as("not told twice").isNull();

            // A store that cannot be read does not clear what was found; a user found gone does.
            String watch = ann.base() + "/environments/" + environment + "/watch";
            var sighting = new HashMap<>(Map.of("subject", "0123456789abcdef", "store", "postgres"));
            sighting.put("state", "UNKNOWN");
            runner.call("/api/runner/watch", Map.of("sightings", List.of(sighting)));
            assertThat(ann.get(watch).json().path("returned").asInt()).isEqualTo(1);
            sighting.put("state", "GONE");
            runner.call("/api/runner/watch", Map.of("sightings", List.of(sighting)));
            var after = ann.get(watch).json();
            assertThat(after.path("users").asInt()).isEqualTo(2);
            assertThat(after.path("returned").asInt()).isZero();
            assertThat(after.path("everReturned").asInt()).as("that it came back is not forgotten").isEqualTo(1);
            assertThat(after.path("results").get(0).path("returnedAt").isNull()).as("still on record").isFalse();
            assertThat(bob.get(bob.base() + "/environments/" + environment + "/watch").json().path("users").asInt())
                    .isZero();
        } finally {
            webhook.stop(0);
        }
    }

    @Test
    void aCiTokenRunsTestsInItsOwnEnvironmentAndNothingElse() throws Exception {
        var ann = signUp("Ann's");
        var reader = signUp("Reader's");
        String environment = ann.testEnvironment("ledger");
        String elsewhere = ann.testEnvironment("other");
        ann.post(ann.base() + "/members", Map.of("email", reader.email, "role", "AUDITOR"));
        String tokens = ann.base() + "/environments/" + environment + "/ci-tokens";
        assertThat(reader.post(tokens, Map.of("name", "ci")).status()).isEqualTo(403);
        var made = ann.post(tokens, Map.of("name", "ci")).json();
        var ci = new Ci(made.path("token").asString());

        assertThat(new Ci("podci_wrong").post("/api/ci/runs", Map.of("scenario", 1, "mode", "guarded")).status())
                .isEqualTo(401);
        assertThat(ci.get(ann.base() + "/apps").status()).as("the token is not a session").isEqualTo(401);
        var started = ci.post("/api/ci/runs", Map.of("scenario", 1, "mode", "guarded", "environmentId", elsewhere));
        assertThat(started.status()).as(started.body()).isEqualTo(201);
        String run = started.json().path("id").asString();
        assertThat(ci.get("/api/ci/runs/" + run).json().path("run").path("environmentId").asString())
                .isEqualTo(environment);
        String other = ann.queueRun(elsewhere);
        assertThat(ci.get("/api/ci/runs/" + other).status()).isEqualTo(404);

        assertThat(ann.send("DELETE", ann.base() + "/ci-tokens/" + made.path("id").asString(), null, true).status())
                .isEqualTo(204);
        assertThat(ci.get("/api/ci/runs/" + run).status()).isEqualTo(401);
    }

    @Test
    void aReportIsSignedAndAnyoneCanCheckIt() throws Exception {
        var ann = signUp("Ann's");
        var bob = signUp("Bob's");
        String environment = ann.testEnvironment("crm");
        var runner = runner(ann, environment);
        String run = ann.queueRun(environment);
        var job = JSON.readTree(runner.call("/api/runner/claim", Map.of("stores", List.of("postgres"))).json()
                .path("job").asString());
        String report = ann.base() + "/runs/" + run + "/report";
        assertThat(ann.post(report, Map.of()).status()).as("not finished").isEqualTo(409);
        runner.call("/api/runner/runs/" + run + "/result", Map.of("leaseToken", job.path("leaseToken").asString(),
                "state", "PASSED", "summary", Map.of("stores", List.of("postgres"), "keptInBackup", 4),
                "findings", List.of()));

        assertThat(bob.post(bob.base() + "/runs/" + run + "/report", Map.of()).status()).isEqualTo(404);
        String id = ann.post(report, Map.of()).json().path("id").asString();
        var signed = ann.get(ann.base() + "/reports/" + id).json();
        String text = signed.path("report").asString();
        var body = JSON.readTree(text);
        assertThat(body.path("checked").path("stores").get(0).asString()).isEqualTo("postgres");
        assertThat(body.path("kept").get(0).asString()).contains("4 of the erased users");
        assertThat(body.path("notCovered").size()).isPositive();
        assertThat(bob.get(bob.base() + "/reports/" + id).status()).isEqualTo(404);

        var anyone = new Person();
        String signature = signed.path("signature").asString();
        assertThat(anyone.send("POST", "/api/public/verify", Map.of("report", text, "signature", signature), false)
                .json().path("valid").asBoolean()).isTrue();
        assertThat(anyone.send("POST", "/api/public/verify",
                Map.of("report", text.replace("PASSED", "BROKEN"), "signature", signature), false)
                .json().path("valid").asBoolean()).isFalse();
        assertThat(anyone.send("POST", "/api/public/verify", Map.of("report", text, "signature", "not base64!"),
                false).json().path("valid").asBoolean()).isFalse();
        // Nor is the signature one for a job: the two are signed differently.
        assertThat(Crypto.verify(runner.serverPublicKey, text.getBytes(StandardCharsets.UTF_8), signature)).isFalse();
    }

    @Test
    void theDashboardCountsRunsAndOnlyItsOwn() throws Exception {
        var ann = signUp("Ann's");
        var bob = signUp("Bob's");
        String environment = ann.testEnvironment("desk");
        var runner = runner(ann, environment);
        for (String state : List.of("BROKEN", "BROKEN", "PASSED")) {
            String run = ann.queueRun(environment);
            var job = JSON.readTree(runner.call("/api/runner/claim", Map.of("stores", List.of("postgres"))).json()
                    .path("job").asString());
            List<Object> findings = state.equals("BROKEN") ? List.of(Map.of("rule", 2, "title", "Gone stays gone",
                    "store", "qdrant", "usersAffected", 3, "cause", "c", "fix", "f", "examples", List.of()))
                    : List.of();
            var reported = runner.call("/api/runner/runs/" + run + "/result", Map.of(
                    "leaseToken", job.path("leaseToken").asString(), "state", state,
                    "summary", Map.of("cameBack", state.equals("BROKEN") ? 3 : 0), "findings", findings));
            assertThat(reported.status()).as(reported.body()).isEqualTo(200);
        }
        var runs = ann.get(ann.base() + "/runs").json();
        assertThat(runs.get(0).path("number").asInt()).as("numbered in order, newest first").isEqualTo(3);
        assertThat(runs.get(2).path("number").asInt()).isEqualTo(1);

        // The latest run passed, so nothing is open.
        var overview = ann.get(ann.base() + "/overview").json();
        assertThat(overview.path("apps").get(0).path("state").asString()).isEqualTo("PASSED");
        assertThat(overview.path("failures").size()).isZero();
        var modes = ann.get(ann.base() + "/runs/" + runs.get(0).path("id").asString() + "/modes").json();
        assertThat(modes.get(0).path("runs").asInt()).isEqualTo(3);
        assertThat(modes.get(0).path("broughtBack").asInt()).isEqualTo(2);
        assertThat(ann.get(ann.base() + "/activity").json().get(0).path("who").asString()).isEqualTo(ann.email);
        for (String path : List.of("/overview", "/activity", "/alert-events", "/schedules", "/watch")) {
            assertThat(bob.get(ann.base() + path).status()).as(path).isEqualTo(404);
        }
        assertThat(bob.get(bob.base() + "/overview").json().path("apps").size()).isZero();
    }

    @Test
    void alertsCanBeChosenAndRunsScheduled() throws Exception {
        var ann = signUp("Ann's");
        var reader = signUp("Reader's");
        String environment = ann.testEnvironment("billing");
        ann.post(ann.base() + "/members", Map.of("email", reader.email, "role", "AUDITOR"));

        String events = ann.base() + "/alert-events";
        assertThat(ann.get(events).json().path("events").size()).isEqualTo(2);
        assertThat(ann.send("PUT", events, Map.of("events", List.of("runner-offline")), true).status())
                .isEqualTo(204);
        assertThat(ann.get(events).json().path("events").get(0).asString()).isEqualTo("runner-offline");
        assertThat(ann.send("PUT", events, Map.of("events", List.of("everything")), true).status()).isEqualTo(400);
        assertThat(reader.send("PUT", events, Map.of("events", List.of()), true).status()).isEqualTo(403);

        String schedule = ann.base() + "/environments/" + environment + "/schedule";
        var nightly = Map.of("scenarios", List.of(1, 2), "mode", "guarded", "at", "02:00");
        assertThat(reader.send("PUT", schedule, nightly, true).status()).isEqualTo(403);
        assertThat(ann.send("PUT", schedule, Map.of("scenarios", List.of(4), "mode", "guarded", "users", 10,
                "deletes", 2, "at", "02:00"), true).status()).as("too few for a kill at every step").isEqualTo(400);
        assertThat(ann.send("PUT", schedule, nightly, true).status()).isEqualTo(204);
        assertThat(ann.get(ann.base() + "/schedules").json().get(0).path("scenarios").size()).isEqualTo(2);

        // Make it due, and let the scheduler find it.
        JdbcClient.create(owner()).sql("UPDATE schedule SET next_at = now() - interval '3 days' WHERE environment_id"
                + " = ?::uuid").param(environment).update();
        for (int i = 0; i < 80 && ann.get(ann.base() + "/runs").json().size() < 2; i++) {
            Thread.sleep(500);
        }
        Thread.sleep(500);
        assertThat(ann.get(ann.base() + "/runs").json().size()).as("once, not once for each night missed")
                .isEqualTo(2);
        assertThat(Instant.parse(ann.get(ann.base() + "/schedules").json().get(0).path("nextAt").asString()))
                .isAfter(Instant.now());
        assertThat(ann.send("DELETE", schedule, null, true).status()).isEqualTo(204);
    }

    @Test
    void aCallerCannotGuessWithoutLimitOrSendWithoutLimit() throws Exception {
        var caller = new Person();
        caller.get("/api/session");
        assertThat(caller.send("POST", "/api/public/verify", Map.of("report", "x".repeat(300_000), "signature", "y"),
                false).status()).isEqualTo(413);
        String email = UUID.randomUUID() + "@example.test";
        for (int i = 0; i < 10; i++) {
            assertThat(caller.post("/api/login", Map.of("email", email, "password", "wrong-password-" + i)).status())
                    .isEqualTo(401);
        }
        assertThat(caller.post("/api/login", Map.of("email", email, "password", "wrong-password")).status())
                .isEqualTo(429);
        var ann = signUp("Ann's");
        for (String address : List.of("http://[fd00:ec2::254]/", "http://100.100.100.200/latest")) {
            assertThat(ann.post(ann.base() + "/alert-channels", Map.of("url", address)).status()).as(address)
                    .isEqualTo(400);
        }
    }

    private Runner runner(Person owner, String environment) throws Exception {
        return new Runner(owner.post(owner.base() + "/environments/" + environment + "/runners", Map.of("name", "r1"))
                .json().path("registrationToken").asString());
    }

    /** A CI job: no cookies, only its token. */
    private class Ci {

        private final String token;

        Ci(String token) {
            this.token = token;
        }

        Response get(String path) throws Exception {
            return send(HttpRequest.newBuilder().GET(), path);
        }

        Response post(String path, Object body) throws Exception {
            return send(HttpRequest.newBuilder().header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))), path);
        }

        private Response send(HttpRequest.Builder request, String path) throws Exception {
            var response = HttpClient.newHttpClient().send(request
                    .uri(URI.create("http://localhost:" + port + path))
                    .header("Authorization", "Bearer " + token).build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        }
    }

    private record Response(int status, String body) {

        JsonNode json() {
            return JSON.readTree(body);
        }
    }

    private Person signUp(String workspace) throws Exception {
        var person = new Person();
        person.get("/api/session");
        person.email = UUID.randomUUID() + "@example.test";
        var response = person.post("/api/signup",
                Map.of("email", person.email, "password", "correct horse battery", "workspace", workspace));
        assertThat(response.status()).isEqualTo(201);
        person.get("/api/session");   // signing in replaces the CSRF token
        person.workspace = person.get("/api/me").json().path("workspaces").get(0).path("id").asString();
        return person;
    }

    /** A browser: keeps cookies and returns the CSRF token. */
    private class Person {

        private final CookieManager cookies = new CookieManager();
        private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();
        String email;
        String workspace;

        String base() {
            return "/api/workspaces/" + workspace;
        }

        Response get(String path) throws Exception {
            return send("GET", path, null, true);
        }

        Response post(String path, Object body) throws Exception {
            return send("POST", path, body, true);
        }

        Response send(String method, String path, Object body, boolean withCsrf) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json")
                    .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
            if (withCsrf) {
                cookies.getCookieStore().getCookies().stream().filter(c -> c.getName().equals("XSRF-TOKEN"))
                        .map(HttpCookie::getValue).findFirst()
                        .ifPresent(token -> request.header("X-XSRF-TOKEN", token));
            }
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        }

        String testEnvironment(String appName) throws Exception {
            String app = post(base() + "/apps", Map.of("name", appName)).json().path("id").asString();
            return post(base() + "/apps/" + app + "/environments", Map.of("name", "test", "kind", "test")).json()
                    .path("id").asString();
        }

        String queueRun(String environment) throws Exception {
            var response = post(base() + "/runs",
                    Map.of("environmentId", environment, "scenario", 2, "mode", "guarded"));
            assertThat(response.status()).as(response.body()).isEqualTo(201);
            return response.json().path("id").asString();
        }
    }

    /** A runner, signing its requests the way the real one does. */
    private class Runner {

        private final KeyPair keys;
        private String id;
        private String serverPublicKey;

        private Runner(KeyPair keys) {
            this.keys = keys;
        }

        Runner(String token) throws Exception {
            this(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
            var registered = new Person().post("/api/runner/register",
                    Map.of("token", token, "publicKey", publicKey())).json();
            id = registered.path("runnerId").asString();
            serverPublicKey = registered.path("serverPublicKey").asString();
        }

        String publicKey() {
            return Base64.getEncoder().encodeToString(keys.getPublic().getEncoded());
        }

        /** Claims to be this runner, with a different private key. */
        Runner impostor() throws Exception {
            var other = new Runner(KeyPairGenerator.getInstance("Ed25519").generateKeyPair());
            other.id = id;
            return other;
        }

        Response call(String path, Object body) throws Exception {
            String text = JSON.writeValueAsString(body);
            String time = Long.toString(System.currentTimeMillis());
            String signed = "POST\n" + path + "\n" + time + "\n"
                    + Base64.getEncoder().encodeToString(Crypto.sha256(text.getBytes(StandardCharsets.UTF_8)));
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json")
                    .header("X-Pod-Runner", id)
                    .header("X-Pod-Time", time)
                    .header("X-Pod-Signature",
                            Crypto.sign(keys.getPrivate(), signed.getBytes(StandardCharsets.UTF_8)))
                    .POST(HttpRequest.BodyPublishers.ofString(text))
                    .build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(), response.body());
        }
    }

    private static long count(JdbcClient jdbc, String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private record Session(SingleConnectionDataSource source) implements AutoCloseable {

        @Override
        public void close() {
            source.destroy();
        }
    }

    private static Session appRole() {
        return new Session(new SingleConnectionDataSource(POSTGRES.getJdbcUrl(), "pod_server_app",
                "pod-app-local", true));
    }

    private static SingleConnectionDataSource owner() {
        return new SingleConnectionDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                true);
    }
}
