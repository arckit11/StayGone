package io.proofofdeletion.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "pod.lease=3s")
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
                    "finding", "audit_log", "data_map")) {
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
