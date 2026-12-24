package io.proofofdeletion.runner.scenario;

import io.proofofdeletion.runner.RunContext;

/** The database is restored from a backup made before the users were deleted. */
class BackupRestore implements Scenario {

    @Override
    public int number() {
        return 8;
    }

    @Override
    public String title() {
        return "A backup from before the deletion is restored";
    }

    @Override
    public void run(RunContext run) {
        run.deleteAll();
        run.awaitTerminal(RunContext.FINISH_WITHIN);
        run.awaitIndexerCaughtUp();

        run.restoreBackup();
        // Read while the app is still down: it is the backup that must hold them, whatever the app does next.
        int restored = run.foundIn("postgres");
        run.requireFelt(restored == run.deleted().size(),
                "the restored database held " + restored + " of the erased users again");
        run.start("app");
        run.stack().awaitApp();
        run.start("indexer");
        run.stack().awaitIndexer();
        run.awaitIndexerCaughtUp();
        run.observe("after the restore");
    }
}
