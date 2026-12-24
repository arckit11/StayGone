package io.proofofdeletion.runner;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.proofofdeletion.runner.probe.Probe;

/** What a scenario works with during one run. */
public class RunContext {

    /** How long a deletion may take, once faults have stopped, to reach a final state. */
    public static final Duration FINISH_WITHIN = Duration.ofSeconds(60);
    private static final int AT_ONCE = 16;

    /** A fake user: the index its markers are planted under, and the ID the app gave it. */
    public record User(int index, String id) {
    }

    private final App app;
    private final Stack stack;
    private final Toxiproxy toxiproxy;
    private final KafkaControl kafka;
    private final List<Probe> probes;
    private final Markers markers;
    private final List<User> deleted;
    private final List<Observation> observations = new ArrayList<>();
    private final Map<Integer, Instant> askedAt = new ConcurrentHashMap<>();
    private final Map<Integer, Duration> timeToComplete = new ConcurrentHashMap<>();
    private final List<String> history = new ArrayList<>();
    private final Instant started = Instant.now();

    RunContext(App app, Stack stack, Toxiproxy toxiproxy, KafkaControl kafka, List<Probe> probes, Markers markers,
               List<User> deleted) {
        this.app = app;
        this.stack = stack;
        this.toxiproxy = toxiproxy;
        this.kafka = kafka;
        this.probes = probes;
        this.markers = markers;
        this.deleted = deleted;
    }

    public App app() {
        return app;
    }

    public Stack stack() {
        return stack;
    }

    public Toxiproxy toxiproxy() {
        return toxiproxy;
    }

    public KafkaControl kafka() {
        return kafka;
    }

    public Markers markers() {
        return markers;
    }

    /** The users this run erases, in the order the seed chose. */
    public List<User> deleted() {
        return deleted;
    }

    public synchronized void note(String event) {
        history.add("+%.1fs %s".formatted(Duration.between(started, Instant.now()).toMillis() / 1000.0, event));
    }

    public void delete(User user) {
        askedAt.putIfAbsent(user.index(), Instant.now());
        note("delete user " + user.index() + ": " + app.delete(user.id()));
    }

    public void delete(List<User> users) {
        note("deleting " + users.size() + " users");
        Parallel.forEach(users, AT_ONCE, this::delete);
    }

    public void deleteAll() {
        delete(deleted);
    }

    public Instant askedAt(User user) {
        return askedAt.get(user.index());
    }

    public Map<Integer, String> states() {
        var states = new ConcurrentHashMap<Integer, String>();
        Parallel.forEach(deleted, AT_ONCE, user -> {
            String state = app.deletionState(user.id());
            states.put(user.index(), state);
            Instant asked = askedAt.get(user.index());
            if (state.equals(App.COMPLETE) && asked != null) {
                timeToComplete.putIfAbsent(user.index(), Duration.between(asked, Instant.now()));
            }
        });
        return new LinkedHashMap<>(states);
    }

    /** Reads the app's statuses, then every store. */
    public Observation observe(String when) {
        var states = states();
        var observation = new Observation(when, states, Snapshot.take(probes, markers));
        observations.add(observation);
        var summary = new LinkedHashMap<String, Integer>();
        observation.snapshot().stores().forEach((store, users) -> summary.put(store,
                (int) deleted.stream().filter(user -> users.containsKey(user.index())).count()));
        long complete = states.values().stream().filter(App.COMPLETE::equals).count();
        note("observed (" + when + "): " + complete + " complete; erased users still found " + summary);
        return observation;
    }

    /**
     * Watches until every deletion has a final state or the limit passes, looking into the stores as deletions
     * complete.
     */
    public void awaitTerminal(Duration limit) {
        long end = System.nanoTime() + limit.toNanos();
        long seenComplete = -1;
        while (true) {
            var states = states();
            boolean all = states.values().stream().allMatch(App::isTerminal);
            long complete = states.values().stream().filter(App.COMPLETE::equals).count();
            boolean expired = System.nanoTime() > end;
            if (complete != seenComplete || all || expired) {
                observe(all ? "all finished" : expired ? "time limit" : "while finishing");
                seenComplete = complete;
            }
            if (all || expired) {
                return;
            }
            Await.sleep(Duration.ofSeconds(1));
        }
    }

    public void awaitIndexerCaughtUp() {
        Await.until("the indexer to catch up", Duration.ofSeconds(90), () -> kafka.lag() == 0);
    }

    /** A fault that did nothing tests nothing, so the run is invalid and never a pass. */
    public void requireFelt(boolean felt, String what) {
        if (!felt) {
            throw new InvalidRun("The fault was not felt: " + what);
        }
        note("fault felt: " + what);
    }

    List<Observation> observations() {
        return observations;
    }

    List<String> history() {
        return history;
    }

    Map<Integer, Duration> timeToComplete() {
        return timeToComplete;
    }
}
