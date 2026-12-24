package io.proofofdeletion.runner;

import java.time.Duration;

/** Waiting for something, with a limit. An exception from the check counts as "not yet". */
public final class Await {

    public interface Check {
        boolean holds() throws Exception;
    }

    private Await() {
    }

    public static boolean within(Duration limit, Check check) {
        long end = System.nanoTime() + limit.toNanos();
        while (true) {
            try {
                if (check.holds()) {
                    return true;
                }
            } catch (Exception e) {
                // Not yet.
            }
            if (System.nanoTime() > end) {
                return false;
            }
            sleep(Duration.ofMillis(200));
        }
    }

    public static void until(String what, Duration limit, Check check) {
        if (!within(limit, check)) {
            throw new IllegalStateException("Gave up waiting for " + what + " after " + limit.toSeconds() + "s");
        }
    }

    public static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
