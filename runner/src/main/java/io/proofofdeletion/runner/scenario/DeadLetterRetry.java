package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Parallel;
import io.proofofdeletion.runner.RunContext;

/**
 * Events fail to be indexed and are set aside. The users are deleted. A day later, on a clock the indexer lets the
 * runner set, the dead letters are tried again.
 */
class DeadLetterRetry implements Scenario {

    @Override
    public int number() {
        return 7;
    }

    @Override
    public String title() {
        return "A dead-letter event is retried a day later";
    }

    @Override
    public void run(RunContext run) {
        run.toxiproxy().disable("qdrant");
        try {
            Parallel.forEach(run.deleted(), 16, user -> run.app().createTicket(user.id(),
                    "failed " + run.markers().plant(user.index(), "late-subject"),
                    "second report " + run.markers().plant(user.index(), "late-body")));
            boolean parked = Await.within(Duration.ofSeconds(120),
                    () -> run.foundIn("dead-letter") == run.deleted().size());
            run.requireFelt(parked, run.foundIn("dead-letter") + " users had an event set aside as a dead letter");
        } finally {
            run.toxiproxy().reset();
        }
        run.awaitIndexerCaughtUp();
        run.deleteAll();
        run.awaitTerminal(RunContext.FINISH_WITHIN);

        run.note("the clock moves on a day, and the dead letters fall due");
        int retried = run.indexer().retryDeadLetters(25);
        run.note(retried + " dead letters were tried again");
        run.observe("after the dead letters were retried");
    }
}
