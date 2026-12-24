package io.proofofdeletion.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.proofofdeletion.runner.scenario.Scenario;

public final class Main {

    private static final String USAGE = """
            Usage: pod run [options]
              --mode normal|retrying|guarded|all     (default all)
              --scenario 1..6|all, or a list 1,3     (default all)
              --seed N                               first seed (default 1)
              --seeds N                              how many seeds (default 1)
              --users N                              users per run (default 500)
              --delete N                             users to erase (default 50)
              --disable-guard NAME                   ledger-filter, write-then-check, key-destroy or second-sweep
              --break-probe STORE                    blind one probe; the run must then be invalid
              --fail-on-violation                    exit 1 if any rule is broken
            Exit status: 0 all runs valid, 1 a rule broken (with --fail-on-violation), 2 a run invalid.""";

    private static final List<String> MODES = List.of("normal", "retrying", "guarded");

    private Main() {
    }

    public static void main(String[] arguments) throws IOException {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "error");
        String mode = "all";
        String scenarios = "all";
        long seed = 1;
        int seeds = 1;
        int users = 500;
        int delete = 50;
        var disabled = new ArrayList<String>();
        String brokenProbe = null;
        boolean failOnViolation = false;

        var args = new ArrayList<>(Arrays.asList(arguments));
        if (args.isEmpty() || !args.removeFirst().equals("run")) {
            usage();
        }
        while (!args.isEmpty()) {
            String option = args.removeFirst();
            if (option.equals("--fail-on-violation")) {
                failOnViolation = true;
                continue;
            }
            if (args.isEmpty()) {
                usage();
            }
            String value = args.removeFirst();
            switch (option) {
                case "--mode" -> mode = value;
                case "--scenario" -> scenarios = value;
                case "--seed" -> seed = Long.parseLong(value);
                case "--seeds" -> seeds = Integer.parseInt(value);
                case "--users" -> users = Integer.parseInt(value);
                case "--delete" -> delete = Integer.parseInt(value);
                case "--disable-guard" -> disabled.add(value);
                case "--break-probe" -> brokenProbe = value;
                default -> usage();
            }
        }
        var modes = mode.equals("all") ? MODES : List.of(mode);
        var chosen = scenarios.equals("all") ? Scenario.all() : Arrays.stream(scenarios.split(","))
                .map(number -> Scenario.all().stream().filter(s -> s.number() == Integer.parseInt(number)).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("No scenario " + number)))
                .toList();
        if (!MODES.containsAll(modes) || delete < 1 || delete > users || seeds < 1) {
            usage();
        }

        var settings = Settings.bundled(Path.of(System.getProperty("pod.repository", ".")).toAbsolutePath());
        var results = Path.of("results", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        Files.createDirectories(results);
        var all = new ArrayList<RunResult>();
        try (var kafka = new KafkaControl(settings.kafka())) {
            var stack = new Stack(settings, kafka);
            stack.startStores();
            // Ctrl-C skips the finally blocks of a run; no fault may outlive the runner that switched it on.
            // (A runner killed outright leaves them until the next run; the watchdog arrives in release 0.2.)
            var toxiproxy = new Toxiproxy(settings.toxiproxyUrl());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stack.unpause("indexer");
                toxiproxy.reset();
            }));
            var run = new Run(settings, stack, kafka);
            for (long s = seed; s < seed + seeds; s++) {
                for (var scenario : chosen) {
                    for (var each : modes) {
                        var directory = results.resolve(each + "-s" + scenario.number() + "-seed" + s);
                        Files.createDirectories(directory);
                        var result = run.execute(new Run.Options(each, scenario, s, users, delete,
                                String.join(",", disabled), brokenProbe), directory);
                        Files.writeString(directory.resolve("run.json"),
                                Http.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
                        System.out.print(Report.run(result));
                        all.add(result);
                        Files.writeString(results.resolve("summary.md"), Report.summary(all));
                    }
                }
            }
        }
        System.out.print(Report.summary(all));
        System.out.println("Results: " + results.toAbsolutePath());
        if (all.stream().anyMatch(result -> !result.valid())) {
            System.exit(2);
        }
        if (failOnViolation && all.stream().anyMatch(result -> !result.findings().isEmpty())) {
            System.exit(1);
        }
    }

    private static void usage() {
        System.err.println(USAGE);
        System.exit(64);
    }
}
