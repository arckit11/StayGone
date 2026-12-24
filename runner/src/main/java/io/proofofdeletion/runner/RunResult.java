package io.proofofdeletion.runner;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** The outcome of one run. An invalid run says why and is never counted as a pass. */
public record RunResult(String mode, int scenario, String title, long seed, int users, int deletedUsers,
                        String disabledGuards, boolean valid, String invalidReason, List<Judge.Finding> findings,
                        int cameBack, int leftBehind, int keptInLog, int unfinished, int keptInBackup, int held,
                        int heldAndLost, List<String> stores,
                        double medianSecondsToComplete, double seconds, Map<Integer, String> subjects,
                        List<String> history, double medianSearchMillis) {

    static RunResult valid(Run.Options options, Judge.Verdict verdict, int keptInBackup, RunContext context,
                           List<String> stores, Events events, long began, double searchMillis) {
        var times = context.timeToComplete().values().stream().map(Duration::toMillis).sorted().toList();
        double median = times.isEmpty() ? -1 : times.get(times.size() / 2) / 1000.0;
        return new RunResult(options.mode(), options.scenario().number(), options.scenario().title(), options.seed(),
                options.users(), options.delete(), options.disabledGuards(), true, null, verdict.findings(),
                verdict.cameBack().size(), verdict.leftBehind().size(), verdict.keptInLog().size(),
                verdict.unfinished().size(), keptInBackup, context.heldAt().size(), verdict.heldAndLost().size(),
                stores, median, elapsed(began), context.subjects(), events.history(), searchMillis);
    }

    static RunResult invalid(Run.Options options, String reason, List<String> stores, Events events, long began) {
        return new RunResult(options.mode(), options.scenario().number(), options.scenario().title(), options.seed(),
                options.users(), options.delete(), options.disabledGuards(), false, reason, List.of(), 0, 0, 0, 0, 0,
                0, 0, stores, -1, elapsed(began), Map.of(), events.history(), -1);
    }

    private static double elapsed(long began) {
        return (System.nanoTime() - began) / 1_000_000_000.0;
    }
}
