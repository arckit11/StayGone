package io.proofofdeletion.runner.connect;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import io.proofofdeletion.runner.App;
import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Events;
import io.proofofdeletion.runner.InvalidRun;
import io.proofofdeletion.runner.Judge;
import io.proofofdeletion.runner.Markers;
import io.proofofdeletion.runner.Observation;
import io.proofofdeletion.runner.Parallel;
import io.proofofdeletion.runner.Redact;
import io.proofofdeletion.runner.RunResult;
import io.proofofdeletion.runner.Snapshot;
import io.proofofdeletion.runner.probe.Probe;

/**
 * One scenario against a connected app. Unlike a run against the bundled stack it empties nothing and needs no test
 * hooks: it works on users it creates itself, with markers no earlier run has used.
 */
public class ConnectedRun {

    /** Numbered from 101, apart from the ten that need the sample app. */
    public record Scenario(int number, String title) {
    }

    public static final Scenario DELETE = new Scenario(101, "Users are deleted, with nothing going wrong");
    public static final Scenario WRITES = new Scenario(102, "Users are changed while they are being deleted");
    public static final Scenario RESTORE = new Scenario(103, "A backup from before the deletion is restored");
    public static final String MODE = "connected";

    public record Options(int scenario, long seed, int users, int delete) {
    }

    private static final int AT_ONCE = 8;
    private static final Duration WAIT = Duration.ofSeconds(60);

    private final AppConfig config;
    private final ConnectedApp app;

    public ConnectedRun(AppConfig config) {
        this.config = config;
        this.app = new ConnectedApp(config.app());
    }

    /** What this app's config is enough for. */
    public static List<Scenario> scenarios(AppConfig config) {
        var possible = new ArrayList<>(List.of(DELETE));
        if (config.app().write() != null) {
            possible.add(WRITES);
        }
        if (config.restore() != null) {
            possible.add(RESTORE);
        }
        return possible;
    }

    public static List<String> stores(AppConfig config) {
        return config.stores().stream().map(AppConfig.Store::type).toList();
    }

    /** Everything one run keeps track of. */
    private final class Context {

        private final Events events;
        private final Markers markers;
        private final Map<String, Integer> numberOf = new ConcurrentHashMap<>();
        private final String[] ids;
        private final List<Probe> probes;
        private final Map<Integer, String> states = new ConcurrentHashMap<>();
        private final List<Observation> observations = new CopyOnWriteArrayList<>();
        private final List<Double> times = new CopyOnWriteArrayList<>();
        private List<Integer> deleted = List.of();

        private Context(Events events, Markers markers, int users) {
            this.events = events;
            this.markers = markers;
            this.ids = new String[users];
            this.probes = ConnectedStores.probes(config, numberOf);
        }

        private void observe(String when) {
            events.checkStillOurs();
            var snapshot = Snapshot.take(probes, markers);
            var observation = new Observation(when, new LinkedHashMap<>(states), snapshot);
            observations.add(observation);
            var summary = new LinkedHashMap<String, Object>();
            snapshot.stores().forEach((store, users) -> summary.put(store,
                    (int) deleted.stream().filter(users::containsKey).count()));
            long complete = states.values().stream().filter(App.COMPLETE::equals).count();
            events.emit(Events.OBSERVATION, null,
                    "observed (" + when + "): " + complete + " complete; erased users still found " + summary,
                    Map.of("when", when, "complete", complete, "deleted", deleted.size(), "found", summary));
        }

        private java.util.function.UnaryOperator<String> markersOf(int user) {
            return field -> markers.plant(user, field);
        }

        private void delete(int user) {
            var asked = Instant.now();
            int status = app.call(config.app().delete(), ids[user], markersOf(user)).status();
            boolean accepted = status >= 200 && status < 300;
            boolean gone = accepted && (config.app().status() == null || Await.within(Duration.ofSeconds(30),
                    () -> config.app().status().gone().contains(app.status(ids[user]).status())));
            states.put(user, gone ? App.COMPLETE : "NEEDS_ATTENTION");
            if (gone) {
                times.add(Duration.between(asked, Instant.now()).toMillis() / 1000.0);
            }
            events.emit(Events.ACTION, null, "delete user " + user + ": HTTP " + status
                    + (gone ? ", gone" : accepted ? ", accepted but still there" : ""));
        }

        private void deleteAll() {
            events.emit(Events.ACTION, null, "deleting " + deleted.size() + " users");
            Parallel.forEach(deleted, AT_ONCE, this::delete);
        }
    }

    public RunResult execute(Options options, Path directory, Events events) {
        var began = System.nanoTime();
        var beganOnTheClock = System.currentTimeMillis();
        var scenario = scenarios(config).stream().filter(s -> s.number() == options.scenario()).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("The config is not enough for scenario "
                        + options.scenario()));
        var context = new Context(events, new Markers(options.seed(), UUID.randomUUID().toString()),
                options.users());
        try {
            ConnectedStores.requireTestEnvironment(config);
            if (!Await.within(Duration.ofSeconds(30), app::healthy)) {
                throw new InvalidRun("The app at " + config.app().url() + " does not answer");
            }
            events.emit(Events.PHASE, null, "creating " + options.users() + " fake users in " + config.name());
            var everyone = IntStream.range(0, options.users()).boxed().toList();
            Parallel.forEach(everyone, AT_ONCE, user -> create(context, user));

            var baseline = awaitBaseline(context, everyone);
            events.emit(Events.PHASE, null, "baseline: the stores show all " + options.users() + " users");

            var order = new ArrayList<>(everyone);
            Collections.shuffle(order, new Random(options.seed()));
            context.deleted = List.copyOf(order.subList(0, options.delete()));
            events.emit(Events.PHASE, null, "scenario " + scenario.number() + ": " + scenario.title());

            int inBackup = 0;
            if (scenario.equals(DELETE)) {
                context.deleteAll();
                context.observe("after the deletions");
            } else if (scenario.equals(WRITES)) {
                writesDuringDeletion(context);
            } else {
                inBackup = restore(context, directory);
            }
            Await.sleep(Duration.ofSeconds(3));
            context.observe("end");

            long slept = System.currentTimeMillis() - beganOnTheClock - (System.nanoTime() - began) / 1_000_000;
            if (slept > 30_000) {
                throw new InvalidRun("The machine was suspended during the run");
            }
            var deleted = new TreeSet<>(context.deleted);
            var others = new TreeSet<>(everyone);
            others.removeAll(deleted);
            var verdict = Judge.judge(deleted, others, baseline, context.observations);
            var times = context.times.stream().sorted().toList();
            var subjects = context.deleted.stream()
                    .collect(Collectors.toMap(user -> user, user -> Redact.hash(context.ids[user])));
            return new RunResult(MODE, scenario.number(), scenario.title(), options.seed(), options.users(),
                    options.delete(), "", true, null, verdict.findings(), verdict.cameBack().size(),
                    verdict.leftBehind().size(), verdict.keptInLog().size(), verdict.unfinished().size(), inBackup, 0,
                    0, stores(config), times.isEmpty() ? -1 : times.get(times.size() / 2), seconds(began), subjects,
                    events.history(), -1);
        } catch (Events.Abandoned e) {
            throw e;
        } catch (InvalidRun e) {
            return invalid(options, scenario, e.getMessage(), events, began);
        } catch (RuntimeException e) {
            events.checkStillOurs();
            return invalid(options, scenario, "The run broke down: " + e, events, began);
        } finally {
            tidyUp(context);
        }
    }

    private RunResult invalid(Options options, Scenario scenario, String reason, Events events, long began) {
        return new RunResult(MODE, scenario.number(), scenario.title(), options.seed(), options.users(),
                options.delete(), "", false, reason, List.of(), 0, 0, 0, 0, 0, 0, 0, stores(config), -1,
                seconds(began), Map.of(), events.history(), -1);
    }

    private static double seconds(long began) {
        return (System.nanoTime() - began) / 1_000_000_000.0;
    }

    private void create(Context context, int user) {
        for (var call : config.app().create()) {
            var response = app.call(call, context.ids[user], context.markersOf(user));
            if (!response.ok() || response.status() == 0) {
                throw new InvalidRun("Creating a user failed: " + call.method() + " " + call.path() + " answered "
                        + response.status() + " " + Redact.clean(response.body()));
            }
            if (context.ids[user] == null) {
                var id = response.json().at(call.id());
                if (id.isMissingNode() || id.isNull()) {
                    throw new InvalidRun("The reply to " + call.path() + " has no ID at " + call.id());
                }
                context.ids[user] = id.asString();
                context.numberOf.put(context.ids[user], user);
            }
        }
    }

    /** Some apps copy data later than the reply, so the stores are given a while to show everyone. */
    private Snapshot awaitBaseline(Context context, List<Integer> everyone) {
        var mustHold = config.stores().stream().filter(store -> !store.notEveryUser()).map(AppConfig.Store::type).toList();
        var users = Set.copyOf(everyone);
        var last = new Snapshot[1];
        boolean complete = Await.within(WAIT, () -> {
            last[0] = Snapshot.take(context.probes, context.markers);
            return Judge.missingAtBaseline(last[0], mustHold, users).isEmpty();
        });
        if (!complete) {
            // One more look outside the wait, so that a store that cannot be read says why.
            var baseline = Snapshot.take(context.probes, context.markers);
            var missing = Judge.missingAtBaseline(baseline, mustHold, users);
            if (!missing.isEmpty()) {
                throw new InvalidRun("Baseline: these stores did not show every user before any deletion, so they "
                        + "cannot show one gone: " + missing);
            }
            return baseline;
        }
        return last[0];
    }

    private void writesDuringDeletion(Context context) {
        var write = config.app().write();
        var accepted = new AtomicInteger();
        Parallel.forEach(context.deleted, AT_ONCE, user -> {
            if (app.call(write, context.ids[user], context.markersOf(user)).status() / 100 == 2) {
                accepted.incrementAndGet();
            }
        });
        if (accepted.get() != context.deleted.size()) {
            throw new InvalidRun("The write call was accepted for " + accepted.get() + " of "
                    + context.deleted.size() + " users before any deletion, so it tests nothing");
        }
        context.events.emit(Events.FAULT_ON, "app", "each user is being changed while they are deleted");
        Parallel.forEach(context.deleted, AT_ONCE, user -> {
            var writer = Thread.ofVirtual().start(() -> {
                for (int i = 0; i < 5; i++) {
                    app.call(write, context.ids[user], context.markersOf(user));
                }
            });
            context.delete(user);
            try {
                writer.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            // And once more after the deletion has answered, as a slow client would.
            app.call(write, context.ids[user], context.markersOf(user));
        });
        context.events.emit(Events.FAULT_FELT, null, "fault felt: writes raced every deletion and followed it");
        context.events.emit(Events.FAULT_OFF, "app", "no more writes are being sent");
        context.observe("after the writes");
    }

    private int restore(Context context, Path directory) {
        var backup = directory.resolve("backup.sql");
        // Ctrl-C skips the finally blocks, which would leave the app stopped and the dump on disk.
        var interrupted = new Thread(() -> {
            command(config.restore().start());
            remove(backup);
        });
        Runtime.getRuntime().addShutdownHook(interrupted);
        try {
            return restoreFrom(context, backup);
        } finally {
            remove(backup);
            Runtime.getRuntime().removeShutdownHook(interrupted);
        }
    }

    /** A dump is a copy of everyone in the database; it is not left lying about. */
    private static void remove(Path backup) {
        try {
            Files.deleteIfExists(backup);
        } catch (IOException e) {
            System.err.println("Could not remove " + backup + ": " + e.getMessage());
        }
    }

    /** @return how many of the erased users the backup held */
    private int restoreFrom(Context context, Path backup) {
        var restore = config.restore();
        var store = config.store("postgres");
        postgres(restore, store, null, backup, "pg_dump", "--clean", "--if-exists");
        context.deleteAll();
        context.observe("after the deletions");

        command(restore.stop());
        context.events.emit(Events.FAULT_ON, "postgres",
                "the database is being restored from a backup taken before the deletion");
        try {
            postgres(restore, store, backup, null, "psql", "-q", "--single-transaction", "-v", "ON_ERROR_STOP=1");
            var probe = context.probes.stream().filter(p -> p.store().equals("postgres")).findFirst().orElseThrow();
            var found = probe.read(context.markers);
            long back = context.deleted.stream().filter(found::containsKey).count();
            if (back != context.deleted.size()) {
                throw new InvalidRun("The fault was not felt: the restored database held " + back + " of "
                        + context.deleted.size() + " erased users");
            }
            context.events.emit(Events.FAULT_FELT, null,
                    "fault felt: the restored database held every erased user again");
        } finally {
            command(restore.start());
            context.events.emit(Events.FAULT_OFF, "postgres", "the restore is finished and the app is started");
        }
        if (!Await.within(WAIT, app::healthy)) {
            throw new InvalidRun("The app did not come back after the restore");
        }
        context.observe("after the restore");
        try {
            var users = context.markers.usersIn(Files.readString(backup));
            users.retainAll(context.deleted);
            return users.size();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Runs pg_dump or psql in a container of the same network, so that neither has to be installed. The password
     * goes in the environment, where other users of the machine cannot read it off the command line.
     */
    private void postgres(AppConfig.Restore restore, AppConfig.Store store, Path input, Path output,
                          String tool, String... options) {
        var url = URI.create(store.url().substring("jdbc:".length()));
        var command = new ArrayList<>(List.of("docker", "run", "--rm", "-i", "--network", "host",
                "-e", "PGPASSWORD", restore.image() == null ? "pgvector/pgvector:0.8.7-pg18" : restore.image(),
                tool, "-h", url.getHost(), "-p", Integer.toString(url.getPort() < 0 ? 5432 : url.getPort()), "-U", store.user(),
                "-d", url.getPath().substring(1)));
        command.addAll(List.of(options));
        run(command, Map.of("PGPASSWORD", store.password()), input, output);
    }

    private void command(List<String> command) {
        if (command != null && !command.isEmpty()) {
            run(command, Map.of(), null, null);
        }
    }

    private void run(List<String> command, Map<String, String> environment, Path input, Path output) {
        try {
            var builder = new ProcessBuilder(command).directory(config.file().getParent().toFile());
            builder.environment().putAll(environment);
            var errors = Files.createTempFile("pod-command", ".log");
            builder.redirectError(errors.toFile());
            builder.redirectOutput(output == null ? ProcessBuilder.Redirect.DISCARD
                    : ProcessBuilder.Redirect.to(output.toFile()));
            if (input != null) {
                builder.redirectInput(input.toFile());
            }
            try {
                var process = builder.start();
                if (process.waitFor() != 0) {
                    throw new IllegalStateException(String.join(" ", command) + " failed: "
                            + Files.readString(errors, StandardCharsets.UTF_8));
                }
            } finally {
                Files.deleteIfExists(errors);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Removes the fake users that are still there, as far as the app lets itself be asked to. */
    private void tidyUp(Context context) {
        var left = IntStream.range(0, context.ids.length)
                .filter(user -> context.ids[user] != null).boxed().toList();
        try {
            Parallel.forEach(left, AT_ONCE,
                    user -> app.call(config.app().delete(), context.ids[user], context.markersOf(user)));
        } catch (RuntimeException e) {
            System.err.println("Some fake users could not be removed: " + e.getMessage());
        }
    }
}
