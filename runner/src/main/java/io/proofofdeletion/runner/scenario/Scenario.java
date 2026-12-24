package io.proofofdeletion.runner.scenario;

import java.util.List;

import io.proofofdeletion.runner.RunContext;

/** One way of failing while users are being deleted. */
public interface Scenario {

    int number();

    String title();

    /**
     * Deletes the run's users under this failure, observing as it goes, and confirms through
     * {@link RunContext#requireFelt} that the failure really happened.
     */
    void run(RunContext run);

    static List<Scenario> all() {
        return List.of(new DelayedEvent(), new ConsumerReplay(), new SlowReader(), new KilledEngine(),
                new LostReply(), new UnreachableStore(), new DeadLetterRetry(), new BackupRestore(),
                new ModelMigration(), new MidwayHold());
    }
}
