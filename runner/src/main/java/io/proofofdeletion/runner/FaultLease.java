package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The runner's promise that it is still there to remove its own faults, renewed every second while a run is on. If
 * it lapses, the {@link Watchdog} removes them. A runner that hangs cannot keep renewing for ever either.
 */
public class FaultLease implements AutoCloseable {

    static final String FILE = "faults.lease";
    private static final Duration VALID = Duration.ofSeconds(6);
    private static final Duration LONGEST_RUN = Duration.ofMinutes(20);

    private final Home home;
    private final ScheduledExecutorService heartbeat;

    /** Starts the watchdog if need be, and fails rather than allow a fault without one. */
    static FaultLease arm(Home home, Settings settings) {
        Watchdog.ensureRunning(home);
        return new FaultLease(home, settings);
    }

    private FaultLease(Home home, Settings settings) {
        this.home = home;
        var deadline = Instant.now().plus(LONGEST_RUN);
        write(settings, deadline);
        heartbeat = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().factory());
        heartbeat.scheduleAtFixedRate(() -> {
            if (Instant.now().isBefore(deadline)) {
                write(settings, deadline);
            }
        }, 1, 1, TimeUnit.SECONDS);
    }

    private void write(Settings settings, Instant deadline) {
        var lease = new Properties();
        lease.setProperty("expiresAt", Long.toString(Instant.now().plus(VALID).toEpochMilli()));
        lease.setProperty("hardDeadline", Long.toString(deadline.toEpochMilli()));
        lease.setProperty("composeFile", settings.composeFile().toString());
        lease.setProperty("toxiproxyUrl", settings.toxiproxyUrl());
        lease.setProperty("appUrl", settings.appUrl());
        try {
            var next = home.file(FILE + ".next");
            try (var out = Files.newBufferedWriter(next, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                lease.store(out, null);
            }
            Files.move(next, home.file(FILE), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Call only once every fault has been removed. */
    @Override
    public void close() {
        heartbeat.shutdown();
        try {
            heartbeat.awaitTermination(5, TimeUnit.SECONDS);
            for (String name : List.of(FILE, FILE + ".next")) {
                Files.deleteIfExists(home.file(name));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
