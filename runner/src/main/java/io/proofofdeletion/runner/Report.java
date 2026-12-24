package io.proofofdeletion.runner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** The command-line report. */
public final class Report {

    private Report() {
    }

    public static String run(RunResult result) {
        var text = new StringBuilder();
        text.append("\nScenario %d: %s%n  mode %s, seed %d, deleting %d of %d users%s%n".formatted(result.scenario(),
                result.title(), result.mode(), result.seed(), result.deletedUsers(), result.users(),
                result.disabledGuards().isEmpty() ? "" : ", guards OFF: " + result.disabledGuards()));
        if (!result.valid()) {
            return text.append("  INVALID  %s%n".formatted(result.invalidReason())).toString();
        }
        for (var rule : Judge.Rule.values()) {
            var broken = result.findings().stream().filter(finding -> finding.rule() == rule).toList();
            String verdict = rule == Judge.Rule.HOLDS_RESPECTED && result.held() == 0 ? "not tested"
                    : broken.isEmpty() ? "held" : "BROKEN";
            String where = broken.stream()
                    .map(finding -> (finding.store().equals("-") ? "" : finding.store() + ": ")
                            + finding.users().size() + " users")
                    .collect(Collectors.joining(", "));
            text.append("  rule %d  %-24s %-10s %s%n".formatted(rule.number, rule.title, verdict, where));
        }
        text.append("  came back to a live store     %d%n".formatted(result.cameBack()));
        text.append("  left behind, never complete   %d%n".formatted(result.leftBehind()));
        text.append("  still readable in Kafka       %d%n".formatted(result.keptInLog()));
        text.append("  kept in the database backup   %d%n".formatted(result.keptInBackup()));
        if (result.held() > 0) {
            text.append("  under legal hold              %d   (%d lost data after the hold)%n"
                    .formatted(result.held(), result.heldAndLost()));
        }
        text.append("  median time to complete       %s%n".formatted(result.medianSecondsToComplete() < 0
                ? "none completed" : "%.1fs".formatted(result.medianSecondsToComplete())));
        return text.append("  run took %.0fs%n".formatted(result.seconds())).toString();
    }

    /** Counts runs, not users: the users of one run fail together. */
    public static String summary(List<RunResult> results) {
        var text = new StringBuilder("\n| Mode | Scenario | Valid runs | Runs where an erased user came back "
                + "| Runs leaving data behind | Runs readable in Kafka | Runs with a rule broken |\n"
                + "|---|---|---|---|---|---|---|\n");
        var groups = new TreeMap<String, List<RunResult>>();
        results.forEach(result -> groups
                .computeIfAbsent(result.mode() + "|" + result.scenario(), key -> new ArrayList<>()).add(result));
        groups.forEach((key, runs) -> {
            var valid = runs.stream().filter(RunResult::valid).toList();
            text.append("| %s | %d | %d of %d | %d | %d | %d | %d |%n".formatted(runs.getFirst().mode(),
                    runs.getFirst().scenario(), valid.size(), runs.size(),
                    valid.stream().filter(run -> run.cameBack() > 0).count(),
                    valid.stream().filter(run -> run.leftBehind() > 0).count(),
                    valid.stream().filter(run -> run.keptInLog() > 0).count(),
                    valid.stream().filter(run -> !run.findings().isEmpty()).count()));
        });
        text.append('\n');
        Map<String, List<RunResult>> modes = results.stream().filter(RunResult::valid)
                .collect(Collectors.groupingBy(RunResult::mode, TreeMap::new, Collectors.toList()));
        modes.forEach((mode, runs) -> {
            long back = runs.stream().filter(run -> run.cameBack() > 0).count();
            text.append("%s: an erased user came back in %d of %d valid runs (%.0f%%)%n".formatted(mode, back,
                    runs.size(), 100.0 * back / runs.size()));
        });
        long invalid = results.stream().filter(result -> !result.valid()).count();
        if (invalid > 0) {
            text.append("%d invalid runs are not counted.%n".formatted(invalid));
        }
        var stores = results.stream().flatMap(result -> result.stores().stream()).distinct()
                .collect(Collectors.joining(", "));
        return text.append("Covers these stores: " + stores + ", with the faults above, "
                + "observed during the run and 3s after it. It proves nothing about other stores, faults or later "
                + "times.\n").toString();
    }
}
