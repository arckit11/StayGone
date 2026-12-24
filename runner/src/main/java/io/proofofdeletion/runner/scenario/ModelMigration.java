package io.proofofdeletion.runner.scenario;

import java.time.Duration;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Indexer;
import io.proofofdeletion.runner.RunContext;

/**
 * The app is moving to a new embedding model: every vector is being copied into a new collection. The new model is
 * slow to answer, and the users are deleted while the copy is waiting for it, with their embeddings in hand.
 */
class ModelMigration implements Scenario {

    private static final Duration DELAY = Duration.ofSeconds(10);

    @Override
    public int number() {
        return 9;
    }

    @Override
    public String title() {
        return "Embeddings are being copied to a new model's collection during deletion";
    }

    @Override
    public void run(RunContext run) {
        run.toxiproxy().slowReplies("model", DELAY.toMillis());
        try {
            run.indexer().startMigration();
            Await.until("the copy to have read the embeddings", Duration.ofSeconds(30),
                    () -> run.indexer().migration().state().equals("embedding"));
            int read = run.indexer().migration().read();
            run.deleteAll();
            var after = run.indexer().migration();
            run.requireFelt(read > 0 && after.state().equals("embedding"), "the copy had read " + read
                    + " embeddings before any deletion and had written none when the last one was asked for");
            run.awaitTerminal(RunContext.FINISH_WITHIN);
            Await.until("the copy to finish", Duration.ofSeconds(60), () -> {
                Indexer.Migration status = run.indexer().migration();
                if (status.state().equals("failed")) {
                    throw new IllegalStateException("The migration failed: " + status.error());
                }
                return status.state().equals("done");
            });
            run.note("the copy wrote " + run.indexer().migration().written() + " embeddings");
        } finally {
            run.toxiproxy().reset();
        }
        run.observe("after the copy finished");
    }
}
