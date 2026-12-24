package io.proofofdeletion.sample.deletion;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.copies.Copies;
import io.proofofdeletion.sample.copies.CopyStore;
import io.proofofdeletion.sample.guard.Artifacts;
import io.proofofdeletion.sample.guard.DeletionLedger;
import io.proofofdeletion.sample.guard.LegalHolds;
import io.proofofdeletion.sample.guard.SubjectKeys;
import io.proofofdeletion.sample.outbox.Outbox;
import io.proofofdeletion.sample.search.AnswerCache;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** What each mode does, and in what order. */
@Component
public class DeletionSteps {

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Outbox outbox;
    private final Copies copies;
    private final AnswerCache cache;
    private final Artifacts artifacts;
    private final DeletionLedger ledger;
    private final SubjectKeys keys;
    private final LegalHolds holds;
    private final ConsumerProgress consumers;
    private final PodProperties properties;
    private final List<Step> steps;

    DeletionSteps(JdbcClient jdbc, TransactionTemplate transaction, Outbox outbox, Copies copies, AnswerCache cache,
                  Artifacts artifacts, DeletionLedger ledger, SubjectKeys keys, LegalHolds holds,
                  ConsumerProgress consumers, PodProperties properties) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.outbox = outbox;
        this.copies = copies;
        this.cache = cache;
        this.artifacts = artifacts;
        this.ledger = ledger;
        this.keys = keys;
        this.holds = holds;
        this.consumers = consumers;
        this.properties = properties;
        this.steps = properties.guarded() ? guardedSteps() : plainSteps();
    }

    List<Step> steps() {
        return steps;
    }

    public List<String> names() {
        return steps.stream().map(Step::name).toList();
    }

    /** The first step that removes data, after which a deletion is under way but unfinished. */
    public String firstRemoval() {
        return properties.guarded() ? copies.all().getFirst().name() : "database";
    }

    /** Normal and retrying modes: the source first, then the copies, as tutorials do. */
    private List<Step> plainSteps() {
        var plain = new ArrayList<Step>();
        plain.add(step("database", this::deleteRows));
        plain.add(step("cache", cache::delete));
        copies.all().forEach(store -> plain.add(step(store.name(), store::delete)));
        return List.copyOf(plain);
    }

    private List<Step> guardedSteps() {
        var guarded = new ArrayList<Step>();
        guarded.add(new Step("hold-check", user -> holds.isHeld(user) ? Step.Outcome.HELD : Step.Outcome.DONE));
        guarded.add(step("ledger", user -> ledger.record(user, consumers.endOffsets())));
        guarded.add(step("cancel-queued", this::cancelQueued));
        // Copies go before the source, because the source shows where the copies are.
        copies.all().forEach(store -> guarded.add(step(store.name(), store::delete)));
        guarded.add(step("cache", this::deleteCached));
        guarded.add(step("database", this::deleteRows));
        if (properties.uses("key-destroy")) {
            guarded.add(step("destroy-key", keys::destroy));
        }
        if (properties.uses("second-sweep")) {
            guarded.add(new Step("sweep", user -> {
                if (!consumers.passed(ledger.positions(user).orElseThrow())) {
                    return Step.Outcome.NOT_YET;
                }
                sweep(user);
                return Step.Outcome.DONE;
            }));
        }
        guarded.add(step("verify", this::verifyGone));
        return List.copyOf(guarded);
    }

    void sweep(UUID user) {
        cancelQueued(user);
        copies.all().forEach(store -> store.delete(user));
        deleteCached(user);
        deleteRows(user);
    }

    private void cancelQueued(UUID user) {
        outbox.discard(user);
        if (properties.uses("cancel-queued")) {
            jdbc.sql("DELETE FROM dead_letter WHERE user_id = ?").param(user).update();
        }
    }

    /** The user's own cached answers, and any shared answer their data went into. */
    private void deleteCached(UUID user) {
        cache.delete(user);
        artifacts.objects(user, "redis").forEach(cache::deleteShared);
        artifacts.forget(user, "redis");
    }

    private void deleteRows(UUID user) {
        transaction.executeWithoutResult(status -> {
            // The user row first: it locks out new tickets, so none can slip in after their events are removed.
            jdbc.sql("DELETE FROM users WHERE id = ?").param(user).update();
            if (properties.guarded()) {
                outbox.discard(user);
            }
        });
    }

    /** Reads every store back. "Complete" is reported only if all of them are clean. */
    private void verifyGone(UUID user) {
        var left = new ArrayList<String>();
        if (jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM users WHERE id = ?)
                            OR EXISTS (SELECT 1 FROM outbox_events WHERE user_id = ?)
                        """)
                .params(user, user).query(Boolean.class).single()) {
            left.add("database");
        }
        if (properties.uses("cancel-queued") && jdbc.sql("SELECT EXISTS (SELECT 1 FROM dead_letter WHERE user_id = ?)")
                .param(user).query(Boolean.class).single()) {
            left.add("dead letters");
        }
        for (CopyStore store : copies.all()) {
            if (store.count(user) > 0) {
                left.add(store.name());
            }
        }
        if (cache.holds(user) || artifacts.objects(user, "redis").stream().anyMatch(cache::holdsShared)) {
            left.add("cache");
        }
        if (properties.uses("key-destroy") && keys.isReadable(user)) {
            left.add("key");
        }
        if (!left.isEmpty()) {
            // Clean up what was found, then fail so that the step is read back again.
            sweep(user);
            throw new IllegalStateException("Still present: " + left);
        }
    }

    private static Step step(String name, Consumer<UUID> action) {
        return new Step(name, user -> {
            action.accept(user);
            return Step.Outcome.DONE;
        });
    }
}
