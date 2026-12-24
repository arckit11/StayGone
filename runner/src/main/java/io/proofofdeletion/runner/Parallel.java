package io.proofofdeletion.runner;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

public final class Parallel {

    private Parallel() {
    }

    /** Runs the action for every item, a few at a time, and waits for all of them. */
    public static <T> void forEach(List<T> items, int atOnce, Consumer<T> action) {
        var slots = new Semaphore(atOnce);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var started = new ArrayList<Future<?>>();
            for (T item : items) {
                slots.acquireUninterruptibly();
                started.add(executor.submit(() -> {
                    try {
                        action.accept(item);
                    } finally {
                        slots.release();
                    }
                }));
            }
            for (var task : started) {
                task.get();
            }
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
