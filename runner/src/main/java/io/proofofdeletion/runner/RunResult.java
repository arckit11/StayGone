package io.proofofdeletion.runner;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** The outcome of one run. An invalid run says why and is never counted as a pass. */
public record RunResult(String mode, int scenario, String title, long seed, int users, int deletedUsers,
                        String disabledGuards, boolean valid, String invalidReason, List<Judge.Finding> findings,
                        int cameBack, int leftBehind, int keptInLog, int unfinished, int keptInBackup,
                        double medianSecondsToComplete, double seconds, List<String> history) {

    static RunResult valid(Run.Options options, Judge.Verdict verdict, int keptInBackup, RunContext context,
                           long began) {
        var times = context.timeToComplete().values().stream().map(Duration::toMillis).sorted().toList();
        double median = times.isEmpty() ? -1 : times.get(times.size() / 2) / 1000.0;
        return new RunResult(options.mode(), options.scenario().number(), options.scenario().title(), options.seed(),
                options.users(), options.delete(), options.disabledGuards(), true, null, verdict.findings(),
                verdict.cameBack().size(), verdict.leftBehind().size(), verdict.keptInLog().size(),
                verdict.unfinished().size(), keptInBackup, median, elapsed(began), List.copyOf(context.history()));
    }

    static RunResult invalid(Run.Options options, String reason, RunContext context, long began) {
        return new RunResult(options.mode(), options.scenario().number(), options.scenario().title(), options.seed(),
                options.users(), options.delete(), options.disabledGuards(), false, reason, List.of(), 0, 0, 0, 0, 0,
                -1, elapsed(began), context == null ? List.of() : new ArrayList<>(context.history()));
    }

    private static double elapsed(long began) {
        return (System.nanoTime() - began) / 1_000_000_000.0;
    }
}
