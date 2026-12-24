package io.proofofdeletion.runner.agent;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import io.proofofdeletion.runner.Http;
import tools.jackson.databind.JsonNode;

/**
 * A job can only name a built-in scenario, a mode and some bounded numbers. There is nothing in it that the runner
 * would execute, and anything outside these bounds is refused even when correctly signed.
 */
record Job(String runId, int attempt, String leaseToken, int scenario, String mode, long seed, int users, int deletes,
           String disabledGuards) {

    private static final Set<String> MODES = Set.of("normal", "retrying", "guarded");
    private static final String CONNECTED = "connected";
    private static final Set<String> GUARDS = Set.of("ledger-filter", "write-then-check", "key-destroy",
            "second-sweep", "cancel-queued", "restore-gate", "hold-recheck");

    static Job parse(String text, String runnerId, List<Integer> offered) {
        JsonNode json = Http.JSON.readTree(text);
        var job = new Job(json.path("runId").asString(), json.path("attempt").asInt(),
                json.path("leaseToken").asString(), json.path("scenario").asInt(), json.path("mode").asString(),
                json.path("seed").asLong(), json.path("users").asInt(), json.path("deletes").asInt(),
                json.path("disabledGuards").asString());
        require(runnerId.equals(json.path("runnerId").asString()), "it is for another runner");
        require(Duration.between(Instant.parse(json.path("issuedAt").asString()), Instant.now()).abs()
                .compareTo(Duration.ofMinutes(5)) < 0, "it is too old, or the clocks disagree");
        require(job.runId.matches("[0-9a-f-]{36}"), "its run ID is malformed");
        require(offered.contains(job.scenario), "it names a scenario this runner did not offer");
        // Scenarios from 101 are those of a connected app, which has no modes to choose between.
        require(job.scenario > 100 ? CONNECTED.equals(job.mode) && job.disabledGuards.isEmpty()
                : MODES.contains(job.mode), "it names no built-in mode");
        require(job.users >= 1 && job.users <= 5000 && job.deletes >= 1 && job.deletes <= job.users,
                "its user counts are out of bounds");
        require(job.disabledGuards.isEmpty() || GUARDS.containsAll(Arrays.asList(job.disabledGuards.split(","))),
                "it names an unknown guard");
        return job;
    }

    private static void require(boolean holds, String why) {
        if (!holds) {
            throw new IllegalArgumentException("Refusing the job: " + why);
        }
    }
}
