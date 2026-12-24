package io.proofofdeletion.sample;

import java.time.Duration;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("pod")
public record PodProperties(Mode mode, Set<String> disabledGuards, boolean testHooks, String qdrantUrl,
                            String modelUrl, GuardDb guard, Duration deletionDeadline, Duration resweepInterval,
                            Duration resweepWindow, Duration cacheTtl, Set<String> stores, String mongoUrl,
                            String elasticsearchUrl, String s3Url, String chromaUrl) {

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
    public static final Set<String> GUARDS = Set.of("ledger-filter", "write-then-check", "key-destroy", "second-sweep",
            "cancel-queued", "restore-gate", "hold-recheck");

    /** The stores beyond the four every deployment has. */
    public static final Set<String> OPTIONAL_STORES = Set.of("pgvector", "elasticsearch", "mongodb", "s3", "chroma");

    public PodProperties {
        disabledGuards = disabledGuards == null ? Set.of() : Set.copyOf(disabledGuards);
        if (!GUARDS.containsAll(disabledGuards)) {
            throw new IllegalArgumentException("Unknown guard in " + disabledGuards + "; known: " + GUARDS);
        }
        stores = stores == null ? Set.of() : Set.copyOf(stores);
        if (!OPTIONAL_STORES.containsAll(stores)) {
            throw new IllegalArgumentException("Unknown store in " + stores + "; known: " + OPTIONAL_STORES);
        }
    }

    public boolean guarded() {
        return mode == Mode.GUARDED;
    }

    public boolean uses(String guard) {
        return guarded() && !disabledGuards.contains(guard);
    }
}
