package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import io.proofofdeletion.runner.probe.KafkaProbe;
import io.proofofdeletion.runner.probe.PostgresProbe;
import io.proofofdeletion.runner.probe.Probe;
import io.proofofdeletion.runner.probe.QdrantProbe;
import io.proofofdeletion.runner.probe.RedisProbe;
import io.proofofdeletion.runner.scenario.Scenario;

/** One scenario, in one mode, with one seed, from empty stores to a verdict. */
public class Run {

    /** The stores every user must be found in before anything is deleted. */
    private static final List<String> BASELINE = List.of("postgres", "redis", "qdrant", "kafka");

    public record Options(String mode, Scenario scenario, long seed, int users, int delete, String disabledGuards,
                          String brokenProbe) {
    }

    private final Settings settings;
    private final Stack stack;
    private final KafkaControl kafka;
    private final Home home;

    Run(Home home, Settings settings, Stack stack, KafkaControl kafka) {
        this.home = home;
        this.settings = settings;
        this.stack = stack;
        this.kafka = kafka;
    }

    RunResult execute(Options options, Path directory, Events events) {
        var began = System.nanoTime();
        var toxiproxy = new Toxiproxy(settings.toxiproxyUrl(), events);
        var markers = new Markers(options.seed());
        var app = new App(settings.appUrl());
        var probes = probes(options.brokenProbe());
        RunContext context = null;
        FaultLease lease = null;
        try {
            lease = FaultLease.arm(home, settings);
            stack.unpause("indexer");
            toxiproxy.reset();
            events.emit(Events.PHASE, null, "emptying the stores and starting the app in " + options.mode()
                    + " mode");
            stack.reset(options.mode(), options.disabledGuards());
            events.checkStillOurs();

            var leftOver = Snapshot.take(probes, markers);
            events.emit(Events.PHASE, null, "creating " + options.users() + " fake users");
            var users = createUsers(app, markers, options.users());
            awaitIndexed(options.users());
            Parallel.forEach(users, 16, user -> app.search(user.id(), "what did I report?"));

            var baseline = Snapshot.take(probes, markers);
            var everyone = users.stream().map(RunContext.User::index).collect(Collectors.toSet());
            var missing = Judge.missingAtBaseline(baseline, BASELINE, everyone);
            if (!missing.isEmpty()) {
                throw new InvalidRun("Baseline: these probes could not find users before any deletion " + missing);
            }
            if (leftOver.stores().values().stream().anyMatch(found -> !found.isEmpty())) {
                throw new InvalidRun("The stores were not empty before the run");
            }
            var backup = directory.resolve("backup.sql");
            stack.backup(backup);

            var order = new ArrayList<>(users);
            Collections.shuffle(order, new Random(options.seed()));
            var deleted = List.copyOf(order.subList(0, options.delete()));
            context = new RunContext(app, stack, toxiproxy, kafka, probes, markers, deleted, events);
            events.emit(Events.PHASE, null, "baseline: every probe found all " + users.size() + " users");
            events.emit(Events.PHASE, null, "scenario " + options.scenario().number() + ": "
                    + options.scenario().title());

            options.scenario().run(context);
            // Settle, then look once more: late writes are the whole point.
            Await.sleep(Duration.ofSeconds(3));
            context.observe("end");

            var deletedIds = deleted.stream().map(RunContext.User::index).collect(Collectors.toSet());
            var others = new TreeSet<>(everyone);
            others.removeAll(deletedIds);
            var verdict = Judge.judge(deletedIds, others, baseline, context.observations());
            return RunResult.valid(options, verdict, inBackup(backup, markers, deletedIds), context, events, began);
        } catch (Events.Abandoned e) {
            throw e;
        } catch (InvalidRun e) {
            return RunResult.invalid(options, e.getMessage(), events, began);
        } catch (RuntimeException e) {
            // A lost lease can surface as whatever it interrupted.
            events.checkStillOurs();
            return RunResult.invalid(options, "The run broke down: " + e, events, began);
        } finally {
            // Whatever happened, leave no fault switched on. Only then give up the lease; if removing them fails,
            // the watchdog tries again.
            stack.unpause("indexer");
            toxiproxy.reset();
            if (lease != null) {
                lease.close();
            }
        }
    }

    private List<Probe> probes(String broken) {
        List<Probe> probes = List.of(
                new PostgresProbe("postgres", settings.appDbUrl(), settings.dbUser(), settings.dbPassword()),
                new PostgresProbe("guard-db", settings.guardDbUrl(), settings.dbUser(), settings.dbPassword()),
                new RedisProbe(settings.redisHost(), settings.redisPort()),
                new QdrantProbe(settings.qdrantUrl()),
                new KafkaProbe(settings.kafka(), settings.guardDbUrl(), settings.dbUser(), settings.dbPassword(),
                        settings.masterKey()));
        if (broken == null) {
            return probes;
        }
        // Deliberately blind, to show that a probe which finds nothing cannot produce a pass.
        return probes.stream().map(probe -> probe.store().equals(broken) ? blind(probe.store()) : probe).toList();
    }

    private static Probe blind(String store) {
        return new Probe() {
            @Override
            public String store() {
                return store;
            }

            @Override
            public java.util.Map<Integer, Set<String>> read(Markers markers) {
                return Probe.empty();
            }
        };
    }

    private static List<RunContext.User> createUsers(App app, Markers markers, int count) {
        var users = new RunContext.User[count];
        Parallel.forEach(IntStream.range(0, count).boxed().toList(), 16, index -> {
            String id = app.createUser(markers.plant(index, "name"), markers.plant(index, "email") + "@example.test",
                    markers.plant(index, "phone"));
            app.createTicket(id, "report " + markers.plant(index, "subject"),
                    "the printer is broken " + markers.plant(index, "body"));
            users[index] = new RunContext.User(index, id);
        });
        return List.of(users);
    }

    private void awaitIndexed(int users) {
        Await.until("every ticket to be indexed", Duration.ofSeconds(120), () -> Http
                .expect("POST", settings.qdrantUrl() + "/collections/tickets/points/count",
                        java.util.Map.of("exact", true))
                .json().path("result").path("count").asLong() == users && kafka.lag() == 0);
    }

    private static int inBackup(Path backup, Markers markers, Set<Integer> deleted) {
        try {
            var found = markers.usersIn(Files.readString(backup));
            found.retainAll(deleted);
            return found.size();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
