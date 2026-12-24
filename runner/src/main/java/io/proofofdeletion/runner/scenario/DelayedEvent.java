package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Parallel;
import io.proofofdeletion.runner.RunContext;

class DelayedEvent implements Scenario {

    @Override
    public int number() {
        return 1;
    }

    @Override
    public String title() {
        return "A delayed \"ticket created\" event arrives after deletion";
    }

    @Override
    public void run(RunContext run) {
        run.stack().pause("indexer");
        try {
            Parallel.forEach(run.deleted(), 16, user -> run.app().createTicket(user.id(),
                    "late " + run.markers().plant(user.index(), "late-subject"),
                    "second report " + run.markers().plant(user.index(), "late-body")));
            // Give the outbox time to hand them to Kafka, where they wait for the indexer.
            Await.until("the events to reach Kafka", Duration.ofSeconds(20),
                    () -> run.kafka().lag() >= run.deleted().size());
            run.requireFelt(true, run.kafka().lag() + " events were waiting when the deletions were asked for");

            run.deleteAll();
            run.awaitTerminal(Duration.ofSeconds(8));   // an engine that waits for consumers cannot finish yet
        } finally {
            run.stack().unpause("indexer");
        }
        run.note("indexer resumed");
        run.awaitIndexerCaughtUp();
        run.awaitTerminal(RunContext.FINISH_WITHIN);
    }
}
