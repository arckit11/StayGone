package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.RunContext;

class UnreachableStore implements Scenario {

    @Override
    public int number() {
        return 6;
    }

    @Override
    public String title() {
        return "Qdrant is unreachable during deletion";
    }

    @Override
    public void run(RunContext run) {
        run.toxiproxy().disable("qdrant");
        try {
            run.deleteAll();
            Await.sleep(Duration.ofSeconds(5));
            var during = run.observe("while Qdrant is unreachable");
            long untouched = run.deleted().stream()
                    .filter(user -> during.snapshot().holds("qdrant", user.index()))
                    .count();
            run.requireFelt(untouched == run.deleted().size(),
                    untouched + " users' points could not be reached");
        } finally {
            run.toxiproxy().reset();
        }
        run.awaitTerminal(RunContext.FINISH_WITHIN);
    }
}
