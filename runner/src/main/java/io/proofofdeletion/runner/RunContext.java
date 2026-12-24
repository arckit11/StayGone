package io.proofofdeletion.runner;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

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
    private final Events events;
    private final Indexer indexer;
    private final Path backup;
    private final Map<Integer, Snapshot> heldAt = new LinkedHashMap<>();

    RunContext(App app, Stack stack, Toxiproxy toxiproxy, KafkaControl kafka, Indexer indexer, List<Probe> probes,
               Markers markers, List<User> deleted, Path backup, Events events) {
        this.indexer = indexer;
        this.backup = backup;
        this.events = events;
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

    public Indexer indexer() {
        return indexer;
    }

    /** How many of the users being erased one store holds something of now. */
    public int foundIn(String store) {
        var probe = probes.stream().filter(p -> p.store().equals(store)).findFirst().orElseThrow();
        var found = probe.read(markers);
        return (int) deleted.stream().filter(user -> found.containsKey(user.index())).count();
    }

    /** Restores the app's database from the backup taken before anything was deleted. */
    public void restoreBackup() {
        events.checkStillOurs();
        stop("app");
        stop("indexer");
        events.emit(Events.FAULT_ON, "postgres",
                "the database is being restored from a backup taken before the deletion");
        stack.restore(backup);
        events.emit(Events.FAULT_OFF, "postgres", "the restore is finished");
    }

    /**
     * Places a legal hold on each user, then reads every store: what is there now is what has to stay. Deletions of
     * these users must be paused while this runs, or the reading would not say what was there when the hold came.
     */
    public Snapshot hold(List<User> users) {
        events.checkStillOurs();
        Parallel.forEach(users, AT_ONCE, user -> app.hold(user.id(), "litigation"));
        var snapshot = Snapshot.take(probes, markers);
        users.forEach(user -> heldAt.put(user.index(), snapshot));
        events.emit(Events.ACTION, null, "a legal hold is accepted for " + users.size() + " users");
        return snapshot;
    }

    Map<Integer, Snapshot> heldAt() {
        return heldAt;
    }

    public Events events() {
        return events;
    }

    public Markers markers() {
        return markers;
    }

    /** The users this run erases, in the order the seed chose. */
    public List<User> deleted() {
        return deleted;
    }

    public void note(String what) {
        events.checkStillOurs();
        events.emit(Events.ACTION, null, what);
    }

    public void pause(String service) {
        events.checkStillOurs();
        stack.pause(service);
        events.emit(Events.FAULT_ON, service, "the " + service + " is paused");
    }

    public void unpause(String service) {
        stack.unpause(service);
        events.emit(Events.FAULT_OFF, service, "the " + service + " is resumed");
    }

    public void stop(String service) {
        events.checkStillOurs();
        stack.stop(service);
        events.emit(Events.FAULT_ON, service, "the " + service + " is stopped");
    }

    public void start(String service) {
        stack.start(service);
        events.emit(Events.FAULT_OFF, service, "the " + service + " is started again");
    }

    /** Arms the sample app's failpoint: it halts just after this step of this user's deletion. */
    public void crashAfter(String step, User user) {
        events.checkStillOurs();
        app.crashAfter(step, user.id());
        events.emit(Events.FAULT_ON, "app", "the app will halt after step \"" + step + "\"");
    }

    public void delete(User user) {
        askedAt.putIfAbsent(user.index(), Instant.now());
        note("delete user " + user.index() + ": " + app.delete(user.id()));
    }

    public void delete(List<User> users) {
        note("deleting " + users.size() + " users");
        Parallel.forEach(users, AT_ONCE, this::delete);
    }

    /** Asks for every deletion at once and does not wait, for when the app is going to sit on the requests. */
    public CompletableFuture<Void> deleteInBackground() {
        note("deleting " + deleted.size() + " users");
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var all = CompletableFuture.allOf(deleted.stream()
                .map(user -> CompletableFuture.runAsync(() -> delete(user), executor))
                .toArray(CompletableFuture[]::new));
        executor.shutdown();
        return all;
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
        events.checkStillOurs();
        var states = states();
        var observation = new Observation(when, states, Snapshot.take(probes, markers));
        observations.add(observation);
        var summary = new LinkedHashMap<String, Integer>();
        observation.snapshot().stores().forEach((store, users) -> summary.put(store,
                (int) deleted.stream().filter(user -> users.containsKey(user.index())).count()));
        long complete = states.values().stream().filter(App.COMPLETE::equals).count();
        events.emit(Events.OBSERVATION, null,
                "observed (" + when + "): " + complete + " complete; erased users still found " + summary,
                Map.of("when", when, "complete", complete, "deleted", deleted.size(), "found", summary));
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
            events.checkStillOurs();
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
        events.emit(Events.FAULT_FELT, null, "fault felt: " + what);
    }

    List<Observation> observations() {
        return observations;
    }

    Map<Integer, String> subjects() {
        var subjects = new java.util.HashMap<Integer, String>();
        deleted.forEach(user -> subjects.put(user.index(), Redact.hash(user.id())));
        return subjects;
    }

    Map<Integer, Duration> timeToComplete() {
        return timeToComplete;
    }
}
