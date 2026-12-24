package io.proofofdeletion.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import io.proofofdeletion.runner.agent.Agent;
import io.proofofdeletion.runner.scenario.Scenario;

public final class Main {

    private static final String USAGE = """
            Usage: pod agent [--register TOKEN --server URL]   collect runs from the server
                   pod run [options]                           run here and print the report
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
        var args = new ArrayList<>(Arrays.asList(arguments));
        String command = args.isEmpty() ? "" : args.removeFirst();
        var home = Home.open();
        switch (command) {
            case "run" -> run(home, args);
            case "agent" -> agent(home, args);
            case "watchdog" -> Watchdog.watch(home);
            default -> usage();
        }
    }

    private static Settings settings() {
        return Settings.bundled(Path.of(System.getProperty("pod.repository", ".")).toAbsolutePath());
    }

    private static void agent(Home home, List<String> args) throws IOException {
        String token = null;
        String server = "http://127.0.0.1:47080";
        while (!args.isEmpty()) {
            String option = args.removeFirst();
            if (args.isEmpty()) {
                usage();
            }
            switch (option) {
                case "--register" -> token = args.removeFirst();
                case "--server" -> server = args.removeFirst().replaceAll("/+$", "");
                default -> usage();
            }
        }
        if (token != null) {
            Agent.register(home, server, token);
        }
        var one = home.tryLock("agent.lock")
                .orElseThrow(() -> new IllegalStateException("An agent is already running on this machine"));
        var settings = settings();
        try (var kafka = new KafkaControl(settings.kafka())) {
            var stack = new Stack(settings, kafka);
            stack.startStores();
            removeFaultsOnExit(settings, stack);
            var run = new Run(home, settings, stack, kafka);
            Agent.serve(home, (job, events) -> {
                // The bundled stores can serve one run at a time, from here or from "pod run".
                Home.Held held = null;
                try {
                    while ((held = Home.tryLockStack(settings).orElse(null)) == null) {
                        events.checkStillOurs();
                        Await.sleep(java.time.Duration.ofSeconds(1));
                    }
                    var directory = home.file("runs").resolve((String) job.get("directory"));
                    Files.createDirectories(directory);
                    var scenario = Scenario.all().stream().filter(s -> s.number() == (int) job.get("scenario"))
                            .findFirst().orElseThrow();
                    return run.execute(new Run.Options((String) job.get("mode"), scenario, (long) job.get("seed"),
                            (int) job.get("users"), (int) job.get("deletes"), (String) job.get("disabledGuards"),
                            null), directory, events);
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                } finally {
                    if (held != null) {
                        held.close();
                    }
                }
            });
        } finally {
            one.close();
        }
    }

    /**
     * Ctrl-C skips the finally blocks of a run. A runner killed outright leaves this undone, and the watchdog does
     * it instead.
     */
    private static void removeFaultsOnExit(Settings settings, Stack stack) {
        var toxiproxy = new Toxiproxy(settings.toxiproxyUrl(), Events.unheard());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stack.unpause("indexer");
            toxiproxy.reset();
        }));
    }

    private static void run(Home home, List<String> args) throws IOException {
        String mode = "all";
        String scenarios = "all";
        long seed = 1;
        int seeds = 1;
        int users = 500;
        int delete = 50;
        var disabled = new ArrayList<String>();
        String brokenProbe = null;
        boolean failOnViolation = false;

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

        var settings = settings();
        var held = Home.tryLockStack(settings).orElse(null);
        if (held == null) {
            throw new IllegalStateException("Another run is using the stores; wait for it to finish");
        }
        var results = Path.of("results", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        Files.createDirectories(results);
        var all = new ArrayList<RunResult>();
        try (var kafka = new KafkaControl(settings.kafka())) {
            var stack = new Stack(settings, kafka);
            stack.startStores();
            removeFaultsOnExit(settings, stack);
            var run = new Run(home, settings, stack, kafka);
            for (long s = seed; s < seed + seeds; s++) {
                for (var scenario : chosen) {
                    for (var each : modes) {
                        var directory = results.resolve(each + "-s" + scenario.number() + "-seed" + s);
                        Files.createDirectories(directory);
                        var result = run.execute(new Run.Options(each, scenario, s, users, delete,
                                String.join(",", disabled), brokenProbe), directory, Events.unheard());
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
