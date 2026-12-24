package io.proofofdeletion.runner.agent;

import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Causes;
import io.proofofdeletion.runner.DataMap;
import io.proofofdeletion.runner.Events;
import io.proofofdeletion.runner.Home;
import io.proofofdeletion.runner.Http;
import io.proofofdeletion.runner.Redact;
import io.proofofdeletion.runner.RunResult;
import io.proofofdeletion.runner.connect.Watch;

/** Collects jobs from the server, runs them beside the stores, and reports back with values removed. */
public final class Agent {

    private Agent() {
    }

    /** Swaps a single-use token for an identity, and saves it. */
    public static void register(Home home, String server, String token) {
        try {
            var keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            var response = Http.send("POST", server + "/api/runner/register", Map.of("token", token,
                    "publicKey", Base64.getEncoder().encodeToString(keys.getPublic().getEncoded())),
                    Duration.ofSeconds(10));
            if (!response.ok()) {
                throw new IllegalStateException("Registration refused: " + response.body());
            }
            var answer = response.json();
            new Identity(server, answer.path("runnerId").asString(),
                    Base64.getEncoder().encodeToString(keys.getPrivate().getEncoded()),
                    answer.path("serverPublicKey").asString(), answer.path("leaseSeconds").asLong()).save(home);
            System.out.println("Registered with " + server + ". Identity saved in " + home.directory());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Keyed hashes of users and what was found for each: nothing that names anyone. */
    public static void sendWatch(Home home, List<Watch.Sighting> sightings, long every, String keep) {
        var identity = Identity.load(home).orElseThrow(() -> new IllegalStateException(
                "Not registered yet: create a runner in the web app and use: pod agent --register"));
        var server = new Server(identity);
        for (int from = 0; from < sightings.size(); from += 500) {
            var batch = sightings.subList(from, Math.min(from + 500, sightings.size()));
            try {
                var response = server.post("/api/runner/watch",
                        Map.of("sightings", batch, "every", every, "keep", keep));
                if (!response.ok()) {
                    System.err.println("The server refused the results: " + response.status());
                }
            } catch (RuntimeException e) {
                // The next look sends the state as it is then.
                System.err.println(e.getMessage());
            }
        }
    }

    /** Field names only, for a person to confirm in the web app. */
    public static void sendDataMap(Home home, List<DataMap.Suggestion> suggestions) {
        var identity = Identity.load(home).orElseThrow(() -> new IllegalStateException(
                "Not registered yet: create a runner in the web app and use: pod agent --register"));
        var response = new Server(identity).post("/api/runner/data-map", Map.of("fields", suggestions));
        if (!response.ok()) {
            throw new IllegalStateException("The server refused the data map: " + response.status());
        }
    }

    /**
     * @param stores  the kinds of store this runner reaches. Addresses and passwords stay here.
     * @param execute runs a job's scenario, reporting into the events given
     */
    public static void serve(Home home, List<String> stores, List<Integer> scenarios,
                             BiFunction<Map<String, Object>, Events, RunResult> execute) {
        var identity = Identity.load(home).orElseThrow(() -> new IllegalStateException(
                "Not registered yet: create a runner in the web app and use --register"));
        var server = new Server(identity);
        System.out.println("Waiting for runs from " + identity.server());
        while (true) {
            try {
                if (!collect(server, identity, stores, scenarios, execute)) {
                    Await.sleep(Duration.ofSeconds(2));
                }
            } catch (RuntimeException e) {
                System.err.println(e.getMessage());
                Await.sleep(Duration.ofSeconds(5));
            }
        }
    }

    private static boolean collect(Server server, Identity identity, List<String> stores, List<Integer> scenarios,
                                   BiFunction<Map<String, Object>, Events, RunResult> execute) {
        var response = server.post("/api/runner/claim", Map.of("stores", stores, "scenarios", scenarios));
        if (response.status() == 204) {
            return false;
        }
        if (!response.ok()) {
            throw new IllegalStateException("The server refused this runner: " + response.status());
        }
        String text = response.json().path("job").asString();
        if (!server.signed(text, response.json().path("signature").asString())) {
            throw new IllegalStateException("Refusing a job that the server did not sign");
        }
        var job = Job.parse(text, identity.runnerId(), scenarios);
        System.out.println("Run " + job.runId() + ": scenario " + job.scenario() + ", " + job.mode()
                + " (attempt " + job.attempt() + ")");
        try (var outbound = new Outbound(server, job, identity.leaseSeconds())) {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("scenario", job.scenario());
            fields.put("mode", job.mode());
            fields.put("seed", job.seed());
            fields.put("users", job.users());
            fields.put("deletes", job.deletes());
            fields.put("disabledGuards", job.disabledGuards());
            fields.put("directory", job.runId() + "-" + job.attempt());
            try {
                var result = execute.apply(fields, outbound.events());
                outbound.finish(upload(job, result));
                System.out.println("Run " + job.runId() + " finished: " + state(result));
            } catch (Events.Abandoned e) {
                System.out.println("Run " + job.runId() + " abandoned: " + e.getMessage());
            }
        }
        return true;
    }

    private static String state(RunResult result) {
        return !result.valid() ? "INVALID" : result.findings().isEmpty() ? "PASSED" : "BROKEN";
    }

    private static Map<String, Object> upload(Job job, RunResult result) {
        var findings = new ArrayList<Map<String, Object>>();
        for (var finding : result.findings()) {
            var explanation = Causes.explain(result.scenario(), finding.rule(), finding.store());
            var examples = finding.examples().stream().map(example -> Map.of(
                    "subject", result.subjects().getOrDefault(example.user(), "another user"),
                    "record", Redact.clean(example.record()),
                    "when", example.when())).toList();
            findings.add(Map.of("rule", finding.rule().number, "title", finding.rule().title, "store",
                    finding.store(), "usersAffected", finding.users().size(), "cause", explanation.cause(),
                    "fix", explanation.fix(), "examples", examples));
        }
        var summary = new LinkedHashMap<String, Object>();
        summary.put("cameBack", result.cameBack());
        summary.put("leftBehind", result.leftBehind());
        summary.put("keptInLog", result.keptInLog());
        summary.put("unfinished", result.unfinished());
        summary.put("keptInBackup", result.keptInBackup());
        summary.put("held", result.held());
        summary.put("heldAndLost", result.heldAndLost());
        summary.put("stores", result.stores());
        summary.put("medianSecondsToComplete", result.medianSecondsToComplete());
        summary.put("seconds", result.seconds());
        summary.put("invalidReason", result.invalidReason() == null ? null : Redact.clean(result.invalidReason()));
        return Map.of("leaseToken", job.leaseToken(), "state", state(result), "findings", findings,
                "summary", summary);
    }
}
