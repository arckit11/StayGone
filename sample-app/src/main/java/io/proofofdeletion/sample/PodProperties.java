package io.proofofdeletion.sample;

import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("pod")
public record PodProperties(Mode mode, Set<String> disabledGuards, boolean testHooks, String qdrantUrl,
                            String modelUrl, GuardDb guard, Duration deletionDeadline, Duration resweepInterval,
                            Duration resweepWindow, Duration cacheTtl) {

    public enum Mode {
        /** Delete the database row, the cache key and the embedding once. */
        NORMAL,
        /** The same steps as a saved workflow with retries. */
        RETRYING,
        /** The full design: ledger, write-then-check, per-user keys, second sweep and read-back. */
        GUARDED
    }

    public record GuardDb(String url, String username, String password, String masterKey) {
    }

    /** The guards that can be switched off one at a time, to show the runner notices. */
    public static final Set<String> GUARDS = Set.of("ledger-filter", "write-then-check", "key-destroy", "second-sweep");

    public PodProperties {
        disabledGuards = disabledGuards == null ? Set.of() : Set.copyOf(disabledGuards);
        if (!GUARDS.containsAll(disabledGuards)) {
            throw new IllegalArgumentException("Unknown guard in " + disabledGuards + "; known: " + GUARDS);
        }
    }

    public boolean guarded() {
        return mode == Mode.GUARDED;
    }

    public boolean uses(String guard) {
        return guarded() && !disabledGuards.contains(guard);
    }
}
