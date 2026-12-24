package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Events;
import io.proofofdeletion.runner.Judge;
import io.proofofdeletion.runner.RunContext;

/**
 * Deletions are stopped once their first data has gone, and half of those users are then put under a legal hold.
 * The hold means that whatever is still there must stay. The other half have no hold and should finish as usual.
 */
class MidwayHold implements Scenario {

    @Override
    public int number() {
        return 10;
    }

    @Override
    public String title() {
        return "A legal hold arrives halfway through a deletion";
    }

    @Override
    public void run(RunContext run) {
        var held = run.deleted().subList(0, (run.deleted().size() + 1) / 2);
        run.app().pauseHalfway(run.deleted().stream().map(RunContext.User::id).toList());
        run.events().emit(Events.FAULT_ON, "engine", "deletions are being stopped halfway");
        var asked = run.deleteInBackground();
        try {
            Await.until("every deletion to be halfway", Duration.ofSeconds(25),
                    () -> run.app().pausedCount() == run.deleted().size());
            var atHold = run.hold(held);
            var states = run.states();
            long caught = held.stream()
                    .filter(user -> atHold.stores().keySet().stream().anyMatch(
                            store -> !Judge.EXEMPT_FROM_HOLDS.contains(store) && atHold.holds(store, user.index())))
                    .filter(user -> !io.proofofdeletion.runner.App.isTerminal(states.get(user.index())))
                    .count();
            run.requireFelt(caught == held.size(), caught + " of " + held.size()
                    + " held users were part way through: some data gone, some still there");
        } finally {
            run.app().release();
            run.events().emit(Events.FAULT_OFF, "engine", "the deletions carry on");
        }
        asked.join();
        run.awaitTerminal(RunContext.FINISH_WITHIN);
    }
}
