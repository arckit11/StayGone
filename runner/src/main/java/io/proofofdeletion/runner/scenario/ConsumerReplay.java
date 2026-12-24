package io.proofofdeletion.runner.scenario;

import io.proofofdeletion.runner.RunContext;

class ConsumerReplay implements Scenario {

    @Override
    public int number() {
        return 2;
    }

    @Override
    public String title() {
        return "A Kafka consumer is reset and replays old events";
    }

    @Override
    public void run(RunContext run) {
        run.deleteAll();
        run.awaitTerminal(RunContext.FINISH_WITHIN);
        run.awaitIndexerCaughtUp();

        run.stack().stop("indexer");
        run.kafka().rewind();
        long waiting = run.kafka().lag();
        run.requireFelt(waiting >= run.deleted().size(), waiting + " old events were queued to be read again");
        run.stack().start("indexer");
        run.stack().awaitIndexer();
        run.awaitIndexerCaughtUp();
        run.observe("after the replay");
    }
}
