package io.proofofdeletion.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/** The runner's own directory on this machine: its identity, the locks and the watchdog's lease. */
public record Home(Path directory) {

    public static Home open() {
        var chosen = System.getProperty("pod.home", System.getenv("POD_HOME"));
        var directory = chosen != null ? Path.of(chosen) : Path.of(System.getProperty("user.home"), ".pod");
        try {
            Files.createDirectories(directory);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new Home(directory.toAbsolutePath());
    }

    public Path file(String name) {
        return directory.resolve(name);
    }

    /** Held until closed, or until the process ends however it ends. Empty if another process holds it. */
    public Optional<Held> tryLock(String name) {
        return lock(file(name));
    }

    /**
     * The lock on a set of stores, which only one run at a time may break. It is named after the stack and not after
     * this home, so that runners with different homes still exclude each other.
     */
    public static Optional<Held> tryLockStack(Settings settings) {
        String stack = Integer.toHexString(settings.composeFile().toString().hashCode());
        return lock(Path.of(System.getProperty("java.io.tmpdir"), "pod-stack-" + stack + ".lock"));
    }

    private static Optional<Held> lock(Path file) {
        try {
            var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock;
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                channel.close();
                return Optional.empty();
            }
            return Optional.of(new Held(channel));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public record Held(FileChannel channel) implements AutoCloseable {

        @Override
        public void close() {
            try {
                channel.close();   // releases the lock
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }
}
