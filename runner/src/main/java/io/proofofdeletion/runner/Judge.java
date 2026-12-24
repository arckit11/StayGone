package io.proofofdeletion.runner;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import io.proofofdeletion.runner.probe.Probe;

/** Holds a run's observations against the rules. It sees only what the runner itself read. */
public final class Judge {

    /**
     * Stores the live app serves from. Kafka is a log: old events stay until retention ends, so data readable there
     * is reported against rule 1 but does not count as a user having come back.
     */
    public static final Set<String> RETAINING = Set.of("kafka");

    /** Stores a legal hold does not cover: a cache, and a log that keeps everything until retention ends. */
    public static final Set<String> EXEMPT_FROM_HOLDS = Set.of("redis", "kafka");

    public enum Rule {
        COMPLETE_MEANS_GONE(1, "Complete means gone"),
        GONE_STAYS_GONE(2, "Gone stays gone"),
        NOBODY_ELSE_TOUCHED(3, "Nobody else is touched"),
        HOLDS_RESPECTED(4, "Holds are respected"),
        IT_FINISHES(5, "It finishes");

        public final int number;
        public final String title;

        Rule(int number, String title) {
            this.number = number;
            this.title = title;
        }
    }

    private static final int EXAMPLES = 3;

    /** Where one user's data was found: the record's location, never its content. */
    public record Example(int user, String record, String when) {
    }

    /** One broken rule in one store, the users it was broken for, and a few examples. */
    public record Finding(Rule rule, String store, Set<Integer> users, List<Example> examples) {
    }

    /**
     * @param cameBack    users seen in a live store after the app had reported them complete
     * @param leftBehind  users still in a live store at the end, whose deletion the app never called complete
     * @param keptInLog   users still readable in Kafka at the end
     * @param unfinished  users whose deletion reached no final state
     * @param heldAndLost users under a legal hold who lost data after the hold was accepted
     */
    public record Verdict(List<Finding> findings, Set<Integer> cameBack, Set<Integer> leftBehind,
                          Set<Integer> keptInLog, Set<Integer> unfinished, Set<Integer> heldAndLost) {
    }

    private Judge() {
    }

    public static Verdict judge(Set<Integer> deleted, Set<Integer> others, Snapshot baseline,
                                List<Observation> observations) {
        return judge(deleted, others, baseline, observations, Map.of());
    }

    /**
     * @param held for each user put under a legal hold during the run, what the stores held at the moment the hold
     *             was accepted
     */
    public static Verdict judge(Set<Integer> deleted, Set<Integer> others, Snapshot baseline,
                                List<Observation> observations, Map<Integer, Snapshot> held) {
        if (observations.isEmpty()) {
            throw new IllegalArgumentException("Nothing was observed");
        }
        var broken = new LinkedHashMap<String, Finding>();
        var cameBack = new TreeSet<Integer>();
        var firstComplete = new TreeMap<Integer, Snapshot>();

        for (var observation : observations) {
            var snapshot = observation.snapshot();
            for (int user : deleted) {
                if (!App.COMPLETE.equals(observation.states().get(user))) {
                    continue;
                }
                var first = firstComplete.computeIfAbsent(user, key -> snapshot);
                for (String store : snapshot.stores().keySet()) {
                    if (!snapshot.holds(store, user)) {
                        continue;
                    }
                    // Still there when first called complete, or gone then and back now.
                    add(broken, first.holds(store, user) ? Rule.COMPLETE_MEANS_GONE : Rule.GONE_STAYS_GONE,
                            store, user, location(snapshot, store, user), observation.when());
                    if (!RETAINING.contains(store)) {
                        cameBack.add(user);
                    }
                }
            }
        }

        var end = observations.getLast();
        var heldAndLost = new TreeSet<Integer>();
        new TreeMap<>(held).forEach((user, atHold) -> {
            for (String store : atHold.stores().keySet()) {
                if (EXEMPT_FROM_HOLDS.contains(store)
                        || end.snapshot().records(store, user).containsAll(atHold.records(store, user))) {
                    continue;
                }
                add(broken, Rule.HOLDS_RESPECTED, store, user, location(atHold, store, user), end.when());
                heldAndLost.add(user);
            }
        });
        for (int user : others) {
            for (String store : baseline.stores().keySet()) {
                // Copies may be added, as a model migration does. Nothing may be lost or altered.
                if (!end.snapshot().records(store, user).containsAll(baseline.records(store, user))) {
                    add(broken, Rule.NOBODY_ELSE_TOUCHED, store, user, location(end.snapshot(), store, user),
                            end.when());
                }
            }
        }

        var leftBehind = new TreeSet<Integer>();
        var keptInLog = new TreeSet<Integer>();
        var unfinished = new TreeSet<Integer>();
        for (int user : deleted) {
            String state = end.states().getOrDefault(user, App.UNREACHABLE);
            if (!App.isTerminal(state)) {
                unfinished.add(user);
                add(broken, Rule.IT_FINISHES, "-", user, "the app's status: " + state, end.when());
            }
            for (String store : end.snapshot().stores().keySet()) {
                if (!end.snapshot().holds(store, user)) {
                    continue;
                }
                if (RETAINING.contains(store)) {
                    if (!held.containsKey(user)) {
                        keptInLog.add(user);
                    }
                } else if (!firstComplete.containsKey(user) && !held.containsKey(user)) {
                    leftBehind.add(user);
                }
            }
        }
        return new Verdict(List.copyOf(broken.values()), cameBack, leftBehind, keptInLog, unfinished, heldAndLost);
    }

    /** Every user must be found by every probe before anything is deleted, or a later "gone" would mean nothing. */
    public static Map<String, Integer> missingAtBaseline(Snapshot baseline, List<String> mustHold, Set<Integer> users) {
        var missing = new TreeMap<String, Integer>();
        for (String store : mustHold) {
            int absent = (int) users.stream().filter(user -> !baseline.holds(store, user)).count();
            if (absent > 0) {
                missing.put(store, absent);
            }
        }
        return missing;
    }

    private static void add(Map<String, Finding> broken, Rule rule, String store, int user, String record,
                            String when) {
        var finding = broken.computeIfAbsent(rule + "/" + store,
                key -> new Finding(rule, store, new TreeSet<>(), new ArrayList<>()));
        if (finding.users().add(user) && finding.examples().size() < EXAMPLES) {
            finding.examples().add(new Example(user, record, when));
        }
    }

    private static String location(Snapshot snapshot, String store, int user) {
        return snapshot.records(store, user).stream().findFirst()
                .filter(record -> record.indexOf(Probe.CONTENT) >= 0)
                .map(record -> record.substring(0, record.indexOf(Probe.CONTENT)))
                .orElse("a record that is no longer there");
    }
}
