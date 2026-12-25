package io.proofofdeletion.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

/**
 * The benchmark: every scenario in every mode, with many seeds. It takes hours, so it keeps each run's result and
 * goes on where it stopped. Confidence is counted over runs, never over users: the users of one run share its
 * timing and fail together, so counting them would claim far more certainty than there is.
 */
public final class Bench {

    /** What one scenario did in one mode, over its valid runs. */
    record Cell(int scenario, String mode, int valid, int invalid, int broken, int broughtBack,
                double medianSecondsToComplete, double medianSearchMillis) {
    }

    private Bench() {
    }

    /**
     * The 95% Wilson score interval for how often something happens, which stays sensible at 0 of 20 and 20 of 20,
     * where the usual one claims certainty.
     */
    static double[] wilson(int hits, int runs) {
        if (runs == 0) {
            return new double[] {0, 1};
        }
        double z = 1.959964;
        double p = (double) hits / runs;
        double denominator = 1 + z * z / runs;
        double centre = (p + z * z / (2 * runs)) / denominator;
        double half = z * Math.sqrt(p * (1 - p) / runs + z * z / (4.0 * runs * runs)) / denominator;
        return new double[] {Math.max(0, centre - half), Math.min(1, centre + half)};
    }

    static Cell cell(int scenario, String mode, List<RunResult> results) {
        var valid = results.stream().filter(RunResult::valid).toList();
        return new Cell(scenario, mode, valid.size(), results.size() - valid.size(),
                count(valid, r -> !r.findings().isEmpty()), count(valid, r -> r.cameBack() > 0),
                median(valid.stream().map(RunResult::medianSecondsToComplete).toList()),
                median(valid.stream().map(RunResult::medianSearchMillis).toList()));
    }

    private static int count(List<RunResult> results, Predicate<RunResult> matching) {
        return (int) results.stream().filter(matching).count();
    }

    /** -1 when nothing was measured. */
    private static double median(List<Double> values) {
        var measured = values.stream().filter(v -> v >= 0).sorted().toList();
        return measured.isEmpty() ? -1 : measured.get(measured.size() / 2);
    }

    static String report(List<Cell> cells, int planned, int users, int delete) {
        // Only valid results: an invalid attempt that was repeated is not a second run.
        int done = cells.stream().mapToInt(Cell::valid).sum();
        var text = new StringBuilder("# Benchmark\n\n");
        text.append(done < planned ? "**Unfinished: " : "**Complete: ").append(done).append(" of ").append(planned)
                .append(" runs.** ").append(users).append(" fake users a run, ").append(delete)
                .append(" deleted. Rates count runs, with 95% Wilson intervals. An invalid run proves nothing and is "
                        + "left out of the rates.\n\n")
                .append("| Scenario | Mode | Valid | Invalid | Broke a rule | 95% interval | Data came back "
                        + "| 95% interval | Median s to complete | Median ms of a search |\n")
                .append("|---|---|---|---|---|---|---|---|---|---|\n");
        for (var c : cells) {
            text.append(String.format(Locale.ROOT, "| %d | %s | %d | %d | %d | %s | %d | %s | %s | %s |%n",
                    c.scenario(), c.mode(), c.valid(), c.invalid(), c.broken(), interval(c.broken(), c.valid()),
                    c.broughtBack(), interval(c.broughtBack(), c.valid()), number(c.medianSecondsToComplete()),
                    number(c.medianSearchMillis())));
        }
        var failed = cells.stream().filter(c -> c.mode().equals("guarded") && c.broken() > 0).toList();
        text.append("\n## Where the guarded design failed\n\n");
        if (cells.stream().noneMatch(c -> c.mode().equals("guarded") && c.valid() > 0)) {
            text.append("No guarded run has finished yet.\n");
        } else if (failed.isEmpty()) {
            text.append("In no valid guarded run so far. The intervals above say how little that rules out.\n");
        } else {
            failed.forEach(c -> text.append("- Scenario ").append(c.scenario()).append(": ").append(c.broken())
                    .append(" of ").append(c.valid()).append(" runs\n"));
        }
        return text.append("""

                ## Not measured

                How long a returned copy stayed readable before a guard removed it. The runner looks at the stores at
                set points, not continuously, so it cannot say. A copy still there at the end of a run is counted
                above as data that came back.
                """).toString();
    }

    private static String interval(int hits, int runs) {
        if (runs == 0) {
            return "–";
        }
        var bounds = wilson(hits, runs);
        return Math.round(bounds[0] * 100) + "–" + Math.round(bounds[1] * 100) + "%";
    }

    private static String number(double value) {
        return value < 0 ? "–" : String.format(Locale.ROOT, "%.1f", value);
    }

    /** One run of the matrix, saved in its own directory. */
    interface Run {
        RunResult run(int scenario, String mode, long seed, Path directory) throws IOException;
    }

    /** What to run: every scenario in every mode, for each seed. */
    record Plan(List<Integer> scenarios, List<String> modes, long firstSeed, int seeds, int users, int delete) {

        int size() {
            return scenarios.size() * modes.size() * seeds;
        }
    }

    /**
     * Runs what has no valid result yet, one seed after another, so that a benchmark stopped early still covers
     * every scenario and mode evenly. No run is started after the limit has passed.
     *
     * @return whether every run of the plan has been made
     */
    static boolean execute(Path out, Plan plan, Duration limit, Run runner) throws IOException {
        long began = System.nanoTime();
        var results = new TreeMap<String, List<RunResult>>();
        var waiting = new ArrayList<Waiting>();
        for (long seed = plan.firstSeed(); seed < plan.firstSeed() + plan.seeds(); seed++) {
            for (int scenario : plan.scenarios()) {
                for (String mode : plan.modes()) {
                    var next = new Waiting(scenario, mode, seed, out.resolve(mode + "-s" + scenario + "-seed" + seed));
                    var earlier = attempts(next.directory(), plan);
                    results.computeIfAbsent(next.cell(), key -> new ArrayList<>()).addAll(earlier);
                    if (earlier.stream().noneMatch(RunResult::valid)) {
                        waiting.add(next);
                    }
                }
            }
        }
        System.out.println(plan.size() - waiting.size() + " of " + plan.size() + " runs are already done.");
        write(out, plan, results);

        int made = 0;
        for (var next : waiting) {
            if (Duration.ofNanos(System.nanoTime() - began).compareTo(limit) >= 0) {
                break;
            }
            Files.createDirectories(next.directory());
            setAside(next.directory());
            var result = runner.run(next.scenario(), next.mode(), next.seed(), next.directory());
            Files.writeString(next.directory().resolve("run.json"),
                    Http.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
            results.get(next.cell()).add(result);
            write(out, plan, results);
            made++;
            var each = Duration.ofNanos((System.nanoTime() - began) / made);
            System.out.printf(Locale.ROOT, "%s scenario %d seed %d: %s. About %.1f hours left.%n", next.mode(),
                    next.scenario(), next.seed(),
                    !result.valid() ? "invalid" : result.findings().isEmpty() ? "no rule broken" : "a rule broken",
                    each.multipliedBy(waiting.size() - made).toSeconds() / 3600.0);
        }
        return made == waiting.size();
    }

    private record Waiting(int scenario, String mode, long seed, Path directory) {

        /** Sorts by scenario, then mode. */
        String cell() {
            return String.format(Locale.ROOT, "%03d %s", scenario, mode);
        }
    }

    private static void write(Path out, Plan plan, Map<String, List<RunResult>> results) throws IOException {
        var cells = results.entrySet().stream().filter(e -> !e.getValue().isEmpty())
                .map(e -> cell(Integer.parseInt(e.getKey().substring(0, 3)), e.getKey().substring(4), e.getValue()))
                .toList();
        Files.createDirectories(out);
        Files.writeString(out.resolve("benchmark.md"), report(cells, plan.size(), plan.users(), plan.delete()));
    }

    /** Every attempt saved for one run: the latest, and any invalid ones before it. */
    private static List<RunResult> attempts(Path directory, Plan plan) throws IOException {
        var found = new ArrayList<RunResult>();
        if (!Files.isDirectory(directory)) {
            return found;
        }
        try (var files = Files.newDirectoryStream(directory, "{run,invalid-*}.json")) {
            for (var file : files) {
                var result = Http.JSON.readValue(Files.readString(file), RunResult.class);
                if (result.users() != plan.users() || result.deletedUsers() != plan.delete()) {
                    throw new IllegalStateException(directory.getParent() + " holds runs with " + result.users()
                            + " users and " + result.deletedUsers() + " deleted. Use those numbers, or another --out.");
                }
                found.add(result);
            }
        }
        return found;
    }

    /** An invalid result is kept, and counted, when its run is made again. */
    private static void setAside(Path directory) throws IOException {
        var last = directory.resolve("run.json");
        if (Files.exists(last)) {
            int n = 1;
            while (Files.exists(directory.resolve("invalid-" + n + ".json"))) {
                n++;
            }
            Files.move(last, directory.resolve("invalid-" + n + ".json"));
        }
    }
}
