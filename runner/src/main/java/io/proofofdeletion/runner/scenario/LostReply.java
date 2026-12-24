package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.App;
import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.RunContext;

class LostReply implements Scenario {

    @Override
    public int number() {
        return 5;
    }

    @Override
    public String title() {
        return "Qdrant applies a delete but the reply is lost";
    }

    @Override
    public void run(RunContext run) {
        run.toxiproxy().loseReplies("qdrant");
        try {
            run.deleteAll();
            Await.sleep(Duration.ofSeconds(5));
            var during = run.observe("while replies are lost");
            long applied = run.deleted().stream()
                    .filter(user -> !during.snapshot().holds("qdrant", user.index()))
                    .filter(user -> !App.COMPLETE.equals(during.states().get(user.index())))
                    .count();
            run.requireFelt(applied > 0,
                    applied + " users' points were deleted although the app had not heard back");
        } finally {
            run.toxiproxy().reset();
        }
        run.awaitTerminal(RunContext.FINISH_WITHIN);
    }
}
