package io.proofofdeletion.runner.scenario;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import io.proofofdeletion.runner.App;
import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.RunContext;

/**
 * A search reads a user's tickets, is held up while the answer is composed, and caches it after the user has been
 * deleted. The model connection is slowed, which the deletion itself never uses.
 */
class SlowReader implements Scenario {

    private static final Duration DELAY = Duration.ofSeconds(8);

    private record Read(App.Answer answer, Instant finished) {
    }

    @Override
    public int number() {
        return 3;
    }

    @Override
    public String title() {
        return "A slow reader refills the cache after it was cleared";
    }

    @Override
    public void run(RunContext run) {
        run.toxiproxy().slowReplies("model", DELAY.toMillis());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var readers = new ArrayList<Future<Read>>();
            for (var user : run.deleted()) {
                // A question not asked before, so that it misses the cache.
                readers.add(executor.submit(() -> {
                    var answer = run.app().search(user.id(), "what was my latest report about?");
                    return new Read(answer, Instant.now());
                }));
            }
            // Embedding the question takes one delay; after it the tickets have been read.
            Await.sleep(DELAY.plusMillis(1500));
            run.deleteAll();
            run.awaitTerminal(RunContext.FINISH_WITHIN);

            int overtaken = 0;
            for (int i = 0; i < readers.size(); i++) {
                var read = get(readers.get(i));
                if (!read.answer().cached() && read.finished().isAfter(run.askedAt(run.deleted().get(i)))) {
                    overtaken++;
                }
            }
            run.requireFelt(overtaken == readers.size(),
                    overtaken + " of " + readers.size() + " readers finished after their user's deletion began");
        } finally {
            run.toxiproxy().reset();
        }
        run.observe("after the slow readers finished");
    }

    private static <T> T get(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("A slow read failed", e.getCause());
        }
    }
}
