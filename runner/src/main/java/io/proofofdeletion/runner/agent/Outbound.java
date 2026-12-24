package io.proofofdeletion.runner.agent;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.proofofdeletion.runner.Await;
import io.proofofdeletion.runner.Events;

/**
 * Keeps the lease on one run alive and sends its events. An event stays in the buffer until the server has
 * confirmed it; the server ignores one it already has.
 */
class Outbound implements AutoCloseable {

    private static final int BATCH = 200;

    private final Server server;
    private final Job job;
    private final long leaseSeconds;
    private final ArrayDeque<Events.Event> waiting = new ArrayDeque<>();
    private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
    private final Events events = new Events(this::queue);
    private volatile long lastHeard = System.nanoTime();
    private volatile boolean lost;

    Outbound(Server server, Job job, long leaseSeconds) {
        this.server = server;
        this.job = job;
        this.leaseSeconds = leaseSeconds;
        long beat = Math.max(1000, leaseSeconds * 1000 / 4);
        executor.scheduleWithFixedDelay(this::heartbeat, beat, beat, TimeUnit.MILLISECONDS);
        executor.scheduleWithFixedDelay(this::send, 200, 300, TimeUnit.MILLISECONDS);
    }

    Events events() {
        return events;
    }

    boolean lost() {
        return lost;
    }

    private void queue(Events.Event event) {
        synchronized (waiting) {
            waiting.add(event);
        }
    }

    private void heartbeat() {
        try {
            var response = server.post("/api/runner/runs/" + job.runId() + "/heartbeat",
                    Map.of("leaseToken", job.leaseToken()));
            if (response.ok()) {
                lastHeard = System.nanoTime();
            } else if (response.status() == 409) {
                lose("the server has taken the run back (cancelled, or the lease expired)");
            }
        } catch (RuntimeException e) {
            System.err.println("Heartbeat failed: " + e.getMessage());
        }
        // Silence for a whole lease means the server has given the run to someone else, or soon will.
        if (System.nanoTime() - lastHeard > Duration.ofSeconds(leaseSeconds).toNanos()) {
            lose("no heartbeat has got through for a whole lease");
        }
    }

    private void lose(String why) {
        lost = true;
        events.abandon(why);
    }

    private synchronized void send() {
        try {
            while (!lost) {
                ArrayList<Events.Event> batch;
                synchronized (waiting) {
                    batch = new ArrayList<>(waiting.stream().limit(BATCH).toList());
                }
                if (batch.isEmpty()) {
                    return;
                }
                var response = server.post("/api/runner/runs/" + job.runId() + "/events",
                        Map.of("leaseToken", job.leaseToken(), "events", batch));
                if (response.status() == 409) {
                    lose("the server has taken the run back");
                } else if (!response.ok()) {
                    System.err.println("The server refused events: " + response.status() + " " + response.body());
                    return;
                } else {
                    synchronized (waiting) {
                        batch.forEach(sent -> waiting.poll());
                    }
                }
            }
        } catch (UncheckedIOException e) {
            System.err.println(e.getMessage() + " (events are kept and sent again)");
        } catch (RuntimeException e) {
            System.err.println("Sending events failed: " + e);
        }
    }

    /** Sends everything still waiting, then the result, trying again while the lease lasts. */
    void finish(Map<String, Object> result) {
        Await.within(Duration.ofSeconds(leaseSeconds * 2), () -> {
            send();
            synchronized (waiting) {
                return lost || waiting.isEmpty();
            }
        });
        boolean sent = !lost && Await.within(Duration.ofSeconds(leaseSeconds * 2), () -> {
            var response = server.post("/api/runner/runs/" + job.runId() + "/result", result);
            if (response.status() == 409) {
                lost = true;
                return true;
            }
            return response.ok();
        });
        if (!sent || lost) {
            System.err.println("The result of run " + job.runId() + " could not be delivered");
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
