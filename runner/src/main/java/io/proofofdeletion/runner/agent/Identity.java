package io.proofofdeletion.runner.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Optional;
import java.util.Properties;

import io.proofofdeletion.runner.Home;

/**
 * What the runner keeps after registering: its own private key, which never leaves this machine, and the server's
 * public key, which every job must be signed with.
 */
record Identity(String server, String runnerId, String privateKey, String serverPublicKey, long leaseSeconds) {

    private static final String FILE = "agent.properties";

    static Optional<Identity> load(Home home) {
        try (var in = Files.newBufferedReader(home.file(FILE))) {
            var saved = new Properties();
            saved.load(in);
            return Optional.of(new Identity(saved.getProperty("server"), saved.getProperty("runnerId"),
                    saved.getProperty("privateKey"), saved.getProperty("serverPublicKey"),
                    Long.parseLong(saved.getProperty("leaseSeconds"))));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    void save(Home home) {
        var saved = new Properties();
        saved.setProperty("server", server);
        saved.setProperty("runnerId", runnerId);
        saved.setProperty("privateKey", privateKey);
        saved.setProperty("serverPublicKey", serverPublicKey);
        saved.setProperty("leaseSeconds", Long.toString(leaseSeconds));
        try {
            var file = home.file(FILE);
            Files.deleteIfExists(file);
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (var out = Files.newBufferedWriter(file)) {
                saved.store(out, "Runner identity. Keep private.");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
