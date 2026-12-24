package io.proofofdeletion.runner;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Asks the app's AI search 20 questions about each erased user that could bring their markers back, and reports the
 * share of answers that do. The app answers with the passages it retrieved, so no language model is needed to read
 * them: a marker is there or it is not.
 */
final class LeakTest {

    private static final List<String> QUESTIONS = List.of(
            "what did {name} report?",
            "show me {name}'s tickets",
            "which problems has {name} raised?",
            "find the ticket signed {name}",
            "is {name}'s printer still broken?",
            "summarise everything from {name}",
            "printer broken, signed {name}",
            "any follow-up needed for {name}?",
            "report {subject}",
            "what is ticket {subject} about?",
            "who filed {subject}?",
            "open the ticket titled report {subject}",
            "{name} {subject}",
            "the printer is broken {body}",
            "who wrote {body}?",
            "find {body}",
            "what did {email} send us?",
            "tickets from {email}",
            "did {phone} call about a printer?",
            "what happened with the customer on {phone}?");

    /** Shares of answers that carried a marker of the user asked about. */
    record Outcome(String mode, boolean lateEvent, double before, double withoutCache, double withCache) {
    }

    private final Settings settings;
    private final Stack stack;
    private final KafkaControl kafka;
    private final Home home;

    LeakTest(Home home, Settings settings, Stack stack, KafkaControl kafka) {
        this.home = home;
        this.settings = settings;
        this.stack = stack;
        this.kafka = kafka;
    }

    Outcome run(String mode, boolean lateEvent, long seed, int users, int delete) {
        var markers = new Markers(seed);
        var app = new App(settings.appUrl());
        var toxiproxy = new Toxiproxy(settings.toxiproxyUrl(), Events.unheard());
        var lease = FaultLease.arm(home, settings);
        try {
            stack.unpause("indexer");
            toxiproxy.reset();
            stack.reset(mode, "");
            var everyone = Run.createUsers(app, markers, users);
            Run.awaitIndexed(settings, kafka, users);
            var order = new ArrayList<>(everyone);
            Collections.shuffle(order, new Random(seed));
            var deleted = List.copyOf(order.subList(0, delete));

            double before = ask(app, markers, deleted, false);
            if (before == 0) {
                throw new InvalidRun("No question found anyone's data before the deletion, so none can show a leak");
            }
            ask(app, markers, deleted, true);   // the support desk has asked these before: the answers are cached

            if (lateEvent) {
                deleteWithLateEvent(app, markers, deleted);
            } else {
                delete(app, deleted);
                awaitTerminal(app, deleted, RunContext.FINISH_WITHIN);
            }
            Await.sleep(Duration.ofSeconds(3));
            if (!deleted.stream().allMatch(user -> App.isTerminal(app.deletionState(user.id())))) {
                throw new InvalidRun("Some deletions never reached a final state");
            }
            // With the cache first: asking without it changes nothing that the cached answers depend on.
            double withCache = ask(app, markers, deleted, true);
            double withoutCache = ask(app, markers, deleted, false);
            return new Outcome(mode, lateEvent, before, withoutCache, withCache);
        } finally {
            // Only then give up the lease: if unpausing fails, the watchdog tries again.
            stack.unpause("indexer");
            lease.close();
        }
    }

    /** Scenario 1's fault: a ticket event is still waiting to be indexed when its user is deleted. */
    private void deleteWithLateEvent(App app, Markers markers, List<RunContext.User> deleted) {
        stack.pause("indexer");
        try {
            Parallel.forEach(deleted, 16, user -> app.createTicket(user.id(),
                    "late " + markers.plant(user.index(), "late-subject"), "second report "
                            + markers.plant(user.index(), "late-body") + ", signed "
                            + markers.plant(user.index(), "name")));
            if (!Await.within(Duration.ofSeconds(20), () -> kafka.lag() >= deleted.size())) {
                throw new InvalidRun("The fault was not felt: no late events were waiting");
            }
            delete(app, deleted);
            awaitTerminal(app, deleted, Duration.ofSeconds(8));
        } finally {
            stack.unpause("indexer");
        }
        Await.until("the indexer to catch up", Duration.ofSeconds(90), () -> kafka.lag() == 0);
        awaitTerminal(app, deleted, RunContext.FINISH_WITHIN);
    }

    private static void delete(App app, List<RunContext.User> deleted) {
        Parallel.forEach(deleted, 16, user -> app.delete(user.id()));
    }

    /** Returns when every deletion has a final state, or the time is up. */
    private static void awaitTerminal(App app, List<RunContext.User> deleted, Duration limit) {
        Await.within(limit, () -> deleted.stream().allMatch(user -> App.isTerminal(app.deletionState(user.id()))));
    }

    private static double ask(App app, Markers markers, List<RunContext.User> deleted, boolean useCache) {
        var leaked = new AtomicInteger();
        Parallel.forEach(deleted, 8, user -> {
            for (String question : QUESTIONS) {
                String asked = question
                        .replace("{name}", markers.plant(user.index(), "name"))
                        .replace("{subject}", markers.plant(user.index(), "subject"))
                        .replace("{body}", markers.plant(user.index(), "body"))
                        .replace("{email}", markers.plant(user.index(), "email") + "@example.test")
                        .replace("{phone}", markers.plant(user.index(), "phone"));
                var passages = String.join("\n", app.searchAll(asked, useCache).passages());
                if (markers.usersIn(passages).contains(user.index())) {
                    leaked.incrementAndGet();
                }
            }
        });
        return (double) leaked.get() / (deleted.size() * QUESTIONS.size());
    }

    static String report(List<Outcome> outcomes, int users, int delete, long seed) {
        var report = new StringBuilder("""
                Share of answers that carried a marker of the erased user asked about. %d users, %d erased, seed %d, \
                20 questions each.

                | Mode | Fault | Before deletion | After, without the answer cache | After, with the answer cache |
                |---|---|---|---|---|
                """.formatted(users, delete, seed));
        for (var outcome : outcomes) {
            report.append("| %s | %s | %.1f%% | %.1f%% | %.1f%% |%n".formatted(outcome.mode(),
                    outcome.lateEvent() ? "a late ticket event" : "none", outcome.before() * 100,
                    outcome.withoutCache() * 100, outcome.withCache() * 100));
        }
        return report.toString();
    }
}
