package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.RunContext;

class KilledEngine implements Scenario {

    @Override
    public int number() {
        return 4;
    }

    @Override
    public String title() {
        return "The engine is killed after each workflow step";
    }

    @Override
    public void run(RunContext run) {
        var steps = run.app().testSteps();
        if (steps.size() > run.deleted().size()) {
            throw new IllegalArgumentException("Delete at least " + steps.size() + " users for this scenario");
        }
        // One user per step: the app dies just after that step of that user's deletion.
        for (int i = 0; i < steps.size(); i++) {
            var victim = run.deleted().get(i);
            run.crashAfter(steps.get(i), victim);
            run.delete(victim);
            boolean died = Await.within(Duration.ofSeconds(30), () -> !run.stack().isRunning("app"));
            run.requireFelt(died, "the app died after step \"" + steps.get(i) + "\"");
            run.start("app");
            run.stack().awaitApp();
        }
        if (run.deleted().size() > steps.size()) {
            run.delete(run.deleted().subList(steps.size(), run.deleted().size()));
        }
        run.awaitTerminal(RunContext.FINISH_WITHIN);
    }
}
