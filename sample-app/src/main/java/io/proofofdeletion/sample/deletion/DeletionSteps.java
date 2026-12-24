package io.proofofdeletion.sample.deletion;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.DeletionLedger;
import io.proofofdeletion.sample.guard.LegalHolds;
import io.proofofdeletion.sample.guard.SubjectKeys;
import io.proofofdeletion.sample.outbox.Outbox;
import io.proofofdeletion.sample.search.AnswerCache;
import io.proofofdeletion.sample.search.VectorStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** What each mode does, and in what order. */
@Component
public class DeletionSteps {

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Outbox outbox;
    private final VectorStore vectors;
    private final AnswerCache cache;
    private final DeletionLedger ledger;
    private final SubjectKeys keys;
    private final LegalHolds holds;
    private final ConsumerProgress consumers;
    private final PodProperties properties;
    private final List<Step> steps;

    DeletionSteps(JdbcClient jdbc, TransactionTemplate transaction, Outbox outbox, VectorStore vectors,
                  AnswerCache cache, DeletionLedger ledger, SubjectKeys keys, LegalHolds holds,
                  ConsumerProgress consumers, PodProperties properties) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.outbox = outbox;
        this.vectors = vectors;
        this.cache = cache;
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

    /** Normal and retrying modes: the source first, then the copies, as tutorials do. */
    private List<Step> plainSteps() {
        return List.of(
                step("database", this::deleteRows),
                step("cache", cache::delete),
                step("vectors", vectors::delete));
    }

    private List<Step> guardedSteps() {
        var guarded = new ArrayList<Step>();
        guarded.add(new Step("hold-check", user -> holds.isHeld(user) ? Step.Outcome.HELD : Step.Outcome.DONE));
        guarded.add(step("ledger", user -> ledger.record(user, consumers.endOffsets())));
        guarded.add(step("cancel-queued", outbox::discard));
        // Copies go before the source, because the source shows where the copies are.
        guarded.add(step("vectors", vectors::delete));
        guarded.add(step("cache", cache::delete));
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
        outbox.discard(user);
        vectors.delete(user);
        cache.delete(user);
        deleteRows(user);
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
        if (vectors.count(user) > 0) {
            left.add("vectors");
        }
        if (cache.holds(user)) {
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
