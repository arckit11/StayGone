package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * A small separate process beside the proxy. When a runner stops renewing its lease, however it died, this removes
 * the faults it left: every toxic and cut connection, a paused indexer, a stopped app. It runs in a session of its
 * own, so that what kills the runner does not kill it.
 */
public final class Watchdog {

    private static final String LOCK = "watchdog.lock";
    private static final Duration IDLE_EXIT = Duration.ofMinutes(30);

    private Watchdog() {
    }

    static void ensureRunning(Home home) {
        if (!running(home)) {
            spawn(home);
            Await.until("the watchdog to start", Duration.ofSeconds(20), () -> running(home));
        }
    }

    private static boolean running(Home home) {
        var lock = home.tryLock(LOCK);
        lock.ifPresent(Home.Held::close);
        return lock.isEmpty();
    }

    private static void spawn(Home home) {
        var jar = System.getProperty("pod.jar");
        if (jar == null) {
            throw new IllegalStateException("Set -Dpod.jar so that the watchdog can be started (./pod does)");
        }
        // It runs from a copy: a rebuild overwrites the runner's jar, and a JVM whose jar changes under it cannot load
        // the classes that cleaning up needs.
        var copy = home.file("watchdog.jar");
        var command = List.of("setsid", Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms16m", "-Xmx64m", "-Dpod.home=" + home.directory(), "-jar", copy.toString(), "watchdog");
        try {
            Files.copy(Path.of(jar), copy, StandardCopyOption.REPLACE_EXISTING);
            new ProcessBuilder(command)
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile()))
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(home.file("watchdog.log").toFile()))
                    .redirectErrorStream(true)
                    .start();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start the watchdog", e);
        }
    }

    static void watch(Home home) {
        var held = home.tryLock(LOCK);
        if (held.isEmpty()) {
            return;   // one is enough
        }
        try (var lock = held.get()) {
            Files.writeString(home.file("watchdog.pid"), Long.toString(ProcessHandle.current().pid()));
            log("watching " + home.file(FaultLease.FILE));
            var lastBusy = Instant.now();
            while (Duration.between(lastBusy, Instant.now()).compareTo(IDLE_EXIT) < 0) {
                var lease = read(home);
                if (lease != null) {
                    lastBusy = Instant.now();
                    if (lapsed(lease)) {
                        cleanUp(home, lease);
                    }
                }
                Await.sleep(Duration.ofSeconds(1));
            }
            log("idle; stopping");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static boolean lapsed(Properties lease) {
        long now = System.currentTimeMillis();
        return now > Long.parseLong(lease.getProperty("expiresAt", "0"))
                || now > Long.parseLong(lease.getProperty("hardDeadline", "0"));
    }

    private static Properties read(Home home) {
        try (var in = Files.newBufferedReader(home.file(FaultLease.FILE))) {
            var lease = new Properties();
            lease.load(in);
            return lease;
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            log("could not read the lease: " + e);
            return null;
        }
    }

    /** Keeps the lease file until the faults are really gone, so that a failed clean-up is tried again. */
    private static void cleanUp(Home home, Properties lease) throws IOException {
        log("the runner's lease lapsed; removing faults");
        boolean clean = true;
        try {
            new Toxiproxy(lease.getProperty("toxiproxyUrl"), Events.unheard()).reset();
        } catch (RuntimeException e) {
            log("could not reset Toxiproxy: " + e.getMessage());
            clean = false;
        }
        var composeFile = lease.getProperty("composeFile");
        // Unpausing what is not paused is an error to compose, so that one's failure says nothing.
        compose(composeFile, "unpause", "indexer");
        clean &= compose(composeFile, "start", "app", "indexer");
        try {
            new App(lease.getProperty("appUrl")).release();
        } catch (RuntimeException e) {
            // An app that has only just started holds no paused deletion.
        }
        var current = read(home);
        boolean stale = current != null && lapsed(current);
        long given = System.currentTimeMillis() - Long.parseLong(lease.getProperty("expiresAt", "0"));
        if (stale && (clean || given > Duration.ofMinutes(5).toMillis())) {
            Files.deleteIfExists(home.file(FaultLease.FILE));
            log(clean ? "faults removed" : "giving up: is the stack still there?");
        }
    }

    private static boolean compose(String file, String... arguments) {
        var command = new ArrayList<>(List.of("docker", "compose", "-f", file));
        command.addAll(List.of(arguments));
        try {
            var process = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            return process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void log(String message) {
        System.out.println(Instant.now() + " watchdog: " + message);
    }
}
