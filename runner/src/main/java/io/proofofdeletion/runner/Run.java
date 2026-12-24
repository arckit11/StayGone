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
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import io.proofofdeletion.runner.scenario.Scenario;

/** One scenario, in one mode, with one seed, from empty stores to a verdict. */
public class Run {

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
        var beganOnTheClock = System.currentTimeMillis();
        var toxiproxy = new Toxiproxy(settings.toxiproxyUrl(), events);
        var markers = new Markers(options.seed());
        var app = new App(settings.appUrl());
        var probes = Probes.of(settings, options.brokenProbe());
        var stores = settings.baselineStores();
        RunContext context = null;
        double searchMillis = -1;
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
            awaitIndexed(settings, kafka, options.users());
            // Each is a first search, so it embeds the question and fills the answer cache: an ordinary request
            // that a guard has work to do on. Its time is what the guard costs those who delete nothing.
            var searches = new ConcurrentLinkedQueue<Long>();
            Parallel.forEach(users, 16, user -> {
                long asked = System.nanoTime();
                app.search(user.id(), "what did I report?");
                searches.add(System.nanoTime() - asked);
            });
            searchMillis = searches.stream().sorted().skip(searches.size() / 2).findFirst().orElse(0L) / 1_000_000.0;

            var baseline = Snapshot.take(probes, markers);
            var everyone = users.stream().map(RunContext.User::index).collect(Collectors.toSet());
            var missing = Judge.missingAtBaseline(baseline, stores, everyone);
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
            context = new RunContext(app, stack, toxiproxy, kafka, new Indexer(settings.indexerUrl()), probes, markers,
                    deleted, backup, events);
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
            requireNoSleep(began, beganOnTheClock);
            var verdict = Judge.judge(deletedIds, others, baseline, context.observations(), context.heldAt());
            return RunResult.valid(options, verdict, inBackup(backup, markers, deletedIds), context, stores, events,
                    began, searchMillis);
        } catch (Events.Abandoned e) {
            throw e;
        } catch (InvalidRun e) {
            return RunResult.invalid(options, e.getMessage(), stores, events, began);
        } catch (RuntimeException e) {
            // A lost lease can surface as whatever it interrupted.
            events.checkStillOurs();
            return RunResult.invalid(options, "The run broke down: " + e, stores, events, began);
        } finally {
            // Whatever happened, leave no fault switched on. Only then give up the lease; if removing them fails,
            // the watchdog tries again.
            stack.unpause("indexer");
            toxiproxy.reset();
            releaseQuietly(app);
            if (lease != null) {
                lease.close();
            }
        }
    }

    /**
     * While a machine is suspended its wall clock moves on and its monotonic clock does not. Cached answers expire
     * meanwhile, and would be counted as data the deletions removed.
     */
    private static void requireNoSleep(long began, long beganOnTheClock) {
        long slept = System.currentTimeMillis() - beganOnTheClock - (System.nanoTime() - began) / 1_000_000;
        if (slept > 30_000) {
            throw new InvalidRun("The machine was suspended for about " + slept / 1000 + " s during the run");
        }
    }

    /** Lets go any deletion still held halfway. The app may not be there to ask, which is as good. */
    private static void releaseQuietly(App app) {
        try {
            app.release();
        } catch (RuntimeException e) {
            // Its paused deletions went with it.
        }
    }

    static List<RunContext.User> createUsers(App app, Markers markers, int count) {
        var users = new RunContext.User[count];
        Parallel.forEach(IntStream.range(0, count).boxed().toList(), 16, index -> {
            String id = app.createUser(markers.plant(index, "name"), markers.plant(index, "email") + "@example.test",
                    markers.plant(index, "phone"));
            app.createTicket(id, "report " + markers.plant(index, "subject"), "the printer is broken "
                    + markers.plant(index, "body") + ", signed " + markers.plant(index, "name"));
            users[index] = new RunContext.User(index, id);
        });
        return List.of(users);
    }

    static void awaitIndexed(Settings settings, KafkaControl kafka, int users) {
        // An offset is committed only once an event has reached every store.
        Await.until("every ticket to be indexed", Duration.ofSeconds(240), () -> Http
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
