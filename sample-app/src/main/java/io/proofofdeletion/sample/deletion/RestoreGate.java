package io.proofofdeletion.sample.deletion;

import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.Ledger;
import io.proofofdeletion.sample.guard.LegalHolds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A restored database takes no traffic until the ledger has been applied to it. This runs on every start, after the
 * migrations and before the web server or any scheduled work, because there is no telling from inside whether the
 * database was restored while the app was down.
 */
@Component
class RestoreGate implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(RestoreGate.class);

    private final Ledger ledger;
    private final LegalHolds holds;
    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final PodProperties properties;

    RestoreGate(Ledger ledger, LegalHolds holds, JdbcClient jdbc, TransactionTemplate transaction,
                PodProperties properties) {
        this.ledger = ledger;
        this.holds = holds;
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.properties = properties;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!properties.uses("restore-gate")) {
            return;
        }
        var held = new HashSet<>(holds.held());
        ledger.restoreGate(held::contains, this::remove);
    }

    private void remove(List<UUID> users) {
        var erased = users.toArray(UUID[]::new);
        transaction.executeWithoutResult(status -> {
            for (String statement : new String[] {
                    "DELETE FROM users WHERE id = ANY(?)",
                    "DELETE FROM outbox_events WHERE user_id = ANY(?)",
                    "DELETE FROM ticket_embedding WHERE user_id = ANY(?)",
                    "DELETE FROM dead_letter WHERE user_id = ANY(?)"}) {
                int removed = jdbc.sql(statement).param(erased).update();
                if (removed > 0) {
                    log.warn("Restore gate removed {} rows of erased users", removed);
                }
            }
        });
    }
}
