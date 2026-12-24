package io.proofofdeletion.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.proofofdeletion.runner.agent.Agent;
import io.proofofdeletion.runner.connect.AppConfig;
import io.proofofdeletion.runner.connect.ConnectedRun;
import io.proofofdeletion.runner.connect.Watch;
import io.proofofdeletion.runner.scenario.Scenario;

public final class Main {

    private static final String USAGE = """
            Usage: pod agent [--register TOKEN --server URL] [--app FILE]
                                                           collect runs from the server
                   pod run [options]                           run here and print the report
                   pod bench [--seeds 20] [--max-minutes N] [--out DIR] [--scenario …] [--mode …]
                                                               the whole matrix, going on where it stopped
                   pod test --app FILE [options]               test an app described by a file (docs/connect.md)
              --scenario 101,102,103|all, --seed N, --users N (default 50), --delete N (default 10),
              --fail-on-violation
                   pod watch add --app FILE id=… [name=…] | --from FILE.csv
                                                               put erased users on this machine's watch list
                   pod watch run --app FILE [--every SECONDS] [--send]
                                                               look for them, changing nothing
                   pod map [--model] [--send] [--stores ...]   suggest which fields hold personal data
                   pod leak [--seed N] [--users N] [--delete N]
                                                               ask the AI search about erased users and report leaks
              --mode normal|retrying|guarded|all     (default all)
              --scenario 1..10|all, or a list 1,3    (default all)
              --seed N                               first seed (default 1)
              --seeds N                              how many seeds (default 1)
              --users N                              users per run (default 500)
              --delete N                             users to erase (default 50)
              --disable-guard NAME                   ledger-filter, write-then-check, key-destroy, second-sweep,
                                                     cancel-queued, restore-gate or hold-recheck
              --break-probe STORE                    blind one probe; the run must then be invalid
              --fail-on-violation                    exit 1 if any rule is broken
              --stores all|core|LIST                 which of pgvector,mongodb,elasticsearch,s3,chroma the app also
                                                     copies into (default all, or $POD_STORES)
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
            case "bench" -> bench(home, args);
            case "test" -> test(home, args);
            case "watch" -> watch(home, args);
            case "agent" -> agent(home, args);
            case "map" -> map(home, args);
            case "leak" -> leak(home, args);
            case "watchdog" -> Watchdog.watch(home);
            default -> usage();
        }
    }

    private static Settings settings(String stores) {
        return Settings.bundled(Path.of(System.getProperty("pod.repository", ".")).toAbsolutePath(),
                Settings.parseStores(stores == null ? System.getenv("POD_STORES") : stores));
    }

    /** --send gives the server the names of the suggested fields, for a person to confirm. No values. */
    private static void map(Home home, List<String> args) throws IOException {
        boolean model = false;
        boolean send = false;
        String stores = null;
        while (!args.isEmpty()) {
            switch (args.removeFirst()) {
                case "--model" -> model = true;
                case "--send" -> send = true;
                case "--stores" -> {
                    if (args.isEmpty()) {
                        usage();
                    }
                    stores = args.removeFirst();
                }
                default -> usage();
            }
        }
        var settings = settings(stores);
        var held = Home.tryLockStack(settings).orElse(null);
        if (held == null) {
            throw new IllegalStateException("Another run is using the stores; wait for it to finish");
        }
        try (held; var kafka = new KafkaControl(settings.kafka())) {
            new Stack(settings, kafka).startStores();
            var map = new DataMap(settings);
            int fields = map.collect();
            var suggestions = map.suggest(model);
            System.out.printf("%-14s %-22s %-24s %-10s %s%n", "STORE", "TABLE OR COLLECTION", "FIELD", "KIND", "BY");
            for (var each : suggestions) {
                System.out.printf("%-14s %-22s %-24s %-10s %s%n", each.store(), each.table(), each.field(),
                        each.category(), each.source());
            }
            System.out.println(suggestions.size() + " of " + fields + " fields suggested as personal data. "
                    + "The assistant misses fields (docs/mapping-results.md): a person has to check the rest.");
            if (send) {
                Agent.sendDataMap(home, suggestions);
                System.out.println("Sent the field names to the server, to be confirmed there.");
            }
        }
    }

    /** Scenarios against a connected app: nothing of the bundled stack is started or emptied. */
    private static void test(Home home, List<String> args) throws IOException {
        Path file = null;
        String scenarios = "all";
        long seed = 1;
        int users = 50;
        int delete = 10;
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
                case "--app" -> file = Path.of(value);
                case "--scenario" -> scenarios = value;
                case "--seed" -> seed = Long.parseLong(value);
                case "--users" -> users = Integer.parseInt(value);
                case "--delete" -> delete = Integer.parseInt(value);
                default -> usage();
            }
        }
        if (file == null || delete < 1 || delete > users || users > 5000) {
            usage();
        }
        var config = load(file);
        var possible = ConnectedRun.scenarios(config);
        var chosen = scenarios.equals("all") ? possible.stream().map(ConnectedRun.Scenario::number).toList()
                : Arrays.stream(scenarios.split(",")).map(Integer::parseInt).toList();
        var one = home.tryLock("app-" + config.name() + ".lock")
                .orElseThrow(() -> new IllegalStateException("Another run is using " + config.name()));
        var results = Path.of("results", config.name() + "-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        var all = new ArrayList<RunResult>();
        try (one) {
            var run = new ConnectedRun(config);
            for (int scenario : chosen) {
                var directory = results.resolve("s" + scenario + "-seed" + seed).toAbsolutePath();
                Files.createDirectories(directory);
                var result = run.execute(new ConnectedRun.Options(scenario, seed, users, delete), directory,
                        Events.unheard());
                Files.writeString(directory.resolve("run.json"),
                        Http.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(result));
                System.out.print(Report.run(result));
                all.add(result);
                Files.writeString(results.resolve("summary.md"), Report.summary(all));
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

    private static void watch(Home home, List<String> args) throws IOException {
        String action = args.isEmpty() ? "" : args.removeFirst();
        Path file = null;
        Path from = null;
        long every = 0;
        boolean send = false;
        var user = new LinkedHashMap<String, String>();
        while (!args.isEmpty()) {
            String option = args.removeFirst();
            switch (option) {
                case "--send" -> send = true;
                case "--app", "--from", "--every" -> {
                    if (args.isEmpty()) {
                        usage();
                    }
                    String value = args.removeFirst();
                    if (option.equals("--app")) {
                        file = Path.of(value);
                    } else if (option.equals("--from")) {
                        from = Path.of(value);
                    } else {
                        every = Long.parseLong(value);
                    }
                }
                default -> {
                    int equals = option.indexOf('=');
                    if (equals < 1) {
                        usage();
                    }
                    user.put(option.substring(0, equals), option.substring(equals + 1));
                }
            }
        }
        if (file == null || !action.equals("add") && !action.equals("run")) {
            usage();
        }
        var watch = new Watch(home, load(file));
        if (action.equals("add")) {
            var users = new ArrayList<Map<String, String>>();
            if (!user.isEmpty()) {
                users.add(user);
            }
            if (from != null) {
                // A plain list: the first line names the identifiers, and no value may contain a comma.
                var lines = Files.readAllLines(from).stream().filter(line -> !line.isBlank()).toList();
                var names = lines.getFirst().split(",");
                for (String line : lines.subList(1, lines.size())) {
                    var values = line.split(",", -1);
                    var row = new LinkedHashMap<String, String>();
                    for (int i = 0; i < names.length && i < values.length; i++) {
                        row.put(names[i].strip(), values[i].strip());
                    }
                    users.add(row);
                }
            }
            if (users.isEmpty()) {
                usage();
            }
            System.out.println(watch.add(users) + " users on the watch list, kept on this machine only.");
            return;
        }
        do {
            var sightings = watch.check();
            long returned = sightings.stream().filter(s -> s.state().equals(Watch.RETURNED)).count();
            System.out.printf("%s  %d users looked for, %d found again%n",
                    LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                    sightings.stream().map(Watch.Sighting::subject).distinct().count(),
                    sightings.stream().filter(s -> s.state().equals(Watch.RETURNED)).map(Watch.Sighting::subject)
                            .distinct().count());
            sightings.stream().filter(s -> !s.state().equals(Watch.GONE)).forEach(
                    s -> System.out.println("  " + s.state() + "  user #" + s.subject() + " in " + s.store()));
            if (send) {
                Agent.sendWatch(home, sightings, every, watch.keep());
            }
            if (every > 0) {
                Await.sleep(java.time.Duration.ofSeconds(every));
            } else if (returned > 0) {
                System.exit(1);
            } else if (sightings.stream().anyMatch(s -> s.state().equals(Watch.UNKNOWN))) {
                System.exit(2);
            }
        } while (every > 0);
    }

    /** A mistake in the file is the user's to fix, so it gets a sentence and not a stack trace. */
    private static AppConfig load(Path file) {
        try {
            return AppConfig.load(file);
        } catch (RuntimeException e) {
            System.err.println("Cannot use " + file + ": " + e.getMessage().lines().findFirst().orElse(""));
            System.exit(64);
            throw e;
        }
    }

    private static void leak(Home home, List<String> args) throws IOException {
        long seed = 1;
        int users = 500;
        int delete = 50;
        while (!args.isEmpty()) {
            String option = args.removeFirst();
            if (args.isEmpty()) {
                usage();
            }
            switch (option) {
                case "--seed" -> seed = Long.parseLong(args.removeFirst());
                case "--users" -> users = Integer.parseInt(args.removeFirst());
                case "--delete" -> delete = Integer.parseInt(args.removeFirst());
                default -> usage();
            }
        }
        if (delete < 1 || delete > users) {
            usage();
        }
        // The search reads Qdrant only, so the other copies are left out.
        var settings = settings("core");
        var held = Home.tryLockStack(settings).orElse(null);
        if (held == null) {
            throw new IllegalStateException("Another run is using the stores; wait for it to finish");
        }
        var results = Path.of("results", "leak-"
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        Files.createDirectories(results);
        var outcomes = new ArrayList<LeakTest.Outcome>();
        try (held; var kafka = new KafkaControl(settings.kafka())) {
            var stack = new Stack(settings, kafka);
            stack.startStores();
            removeFaultsOnExit(settings, stack);
            var test = new LeakTest(home, settings, stack, kafka);
            for (boolean late : new boolean[] {false, true}) {
                for (var mode : MODES) {
                    System.out.println("Asking in " + mode + " mode" + (late ? ", with a late event" : "") + "…");
                    outcomes.add(test.run(mode, late, seed, users, delete));
                    Files.writeString(results.resolve("leak.md"),
                            LeakTest.report(outcomes, users, delete, seed));
                }
            }
        } catch (InvalidRun e) {
            System.err.println("The leak test is invalid: " + e.getMessage());
            System.exit(2);
        }
        System.out.print(LeakTest.report(outcomes, users, delete, seed));
        System.out.println("Results: " + results.toAbsolutePath());
    }

    private static void agent(Home home, List<String> args) throws IOException {
        String token = null;
        String server = "http://127.0.0.1:47080";
        String stores = null;
        Path app = null;
        while (!args.isEmpty()) {
            String option = args.removeFirst();
            if (args.isEmpty()) {
                usage();
            }
            switch (option) {
                case "--register" -> token = args.removeFirst();
                case "--server" -> server = args.removeFirst().replaceAll("/+$", "");
                case "--stores" -> stores = args.removeFirst();
                case "--app" -> app = Path.of(args.removeFirst());
                default -> usage();
            }
        }
        var config = app == null ? null : load(app);
        if (token != null) {
            Agent.register(home, server, token);
        }
        var one = home.tryLock("agent.lock")
                .orElseThrow(() -> new IllegalStateException("An agent is already running on this machine"));
        if (config != null) {
            try (one) {
                serve(home, config);
            }
            return;
        }
        var settings = settings(stores);
        try (var kafka = new KafkaControl(settings.kafka())) {
            var stack = new Stack(settings, kafka);
            stack.startStores();
            removeFaultsOnExit(settings, stack);
            var run = new Run(home, settings, stack, kafka);
            var scenarios = Scenario.all().stream().map(Scenario::number).toList();
            Agent.serve(home, settings.baselineStores(), scenarios, (job, events) -> {
                // The bundled stores can serve one run at a time, from here or from "pod run".
                Home.Held held = null;
                try {
                    while ((held = Home.tryLockStack(settings).orElse(null)) == null) {
                        events.checkStillOurs();
                        Await.sleep(Duration.ofSeconds(1));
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

    private static void serve(Home home, AppConfig config) {
        var run = new ConnectedRun(config);
        var scenarios = ConnectedRun.scenarios(config).stream().map(ConnectedRun.Scenario::number).toList();
        Agent.serve(home, ConnectedRun.stores(config), scenarios, (job, events) -> {
            try {
                var directory = home.file("runs").resolve((String) job.get("directory"));
                Files.createDirectories(directory);
                return run.execute(new ConnectedRun.Options((int) job.get("scenario"), (long) job.get("seed"),
                        (int) job.get("users"), (int) job.get("deletes")), directory, events);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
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
        String stores = null;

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
                case "--stores" -> stores = value;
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

        var settings = settings(stores);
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

    /** The benchmark takes hours: what it has done is kept, and the same command goes on from there. */
    private static void bench(Home home, List<String> args) throws IOException {
        var out = Path.of("results", "bench");
        String mode = "all";
        String scenarios = "all";
        long seed = 1;
        int seeds = 20;
        int users = 500;
        int delete = 50;
        var limit = Duration.ofDays(30);
        while (args.size() >= 2) {
            String option = args.removeFirst();
            String value = args.removeFirst();
            switch (option) {
                case "--mode" -> mode = value;
                case "--scenario" -> scenarios = value;
                case "--seed" -> seed = Long.parseLong(value);
                case "--seeds" -> seeds = Integer.parseInt(value);
                case "--users" -> users = Integer.parseInt(value);
                case "--delete" -> delete = Integer.parseInt(value);
                case "--out" -> out = Path.of(value);
                case "--max-minutes" -> limit = Duration.ofMinutes(Long.parseLong(value));
                default -> usage();
            }
        }
        var modes = mode.equals("all") ? MODES : List.of(mode);
        var all = Scenario.all().stream().map(Scenario::number).toList();
        var chosen = scenarios.equals("all") ? all
                : Arrays.stream(scenarios.split(",")).map(Integer::valueOf).toList();
        if (!args.isEmpty() || !MODES.containsAll(modes) || !all.containsAll(chosen) || delete < 1 || delete > users
                || seeds < 1) {
            usage();
        }
        var plan = new Bench.Plan(chosen, modes, seed, seeds, users, delete);

        var settings = settings(null);
        var held = Home.tryLockStack(settings).orElse(null);
        if (held == null) {
            throw new IllegalStateException("Another run is using the stores; wait for it to finish");
        }
        boolean finished;
        try (held; var kafka = new KafkaControl(settings.kafka())) {
            var stack = new Stack(settings, kafka);
            stack.startStores();
            removeFaultsOnExit(settings, stack);
            var run = new Run(home, settings, stack, kafka);
            int usersEach = users;
            int deleteEach = delete;
            finished = Bench.execute(out, plan, limit, (number, each, s, directory) -> {
                var scenario = Scenario.all().stream().filter(x -> x.number() == number).findFirst().orElseThrow();
                return run.execute(new Run.Options(each, scenario, s, usersEach, deleteEach, "", null), directory,
                        Events.unheard());
            });
        }
        System.out.println("Report: " + out.resolve("benchmark.md").toAbsolutePath());
        if (!finished) {
            System.out.println("Not finished. The same command goes on from here.");
        }
    }

    private static void usage() {
        System.err.println(USAGE);
        System.exit(64);
    }
}
