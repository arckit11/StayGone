package io.proofofdeletion.server.db;

import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Says whose data a transaction may see. Every query on a workspace table happens inside one of these; outside
 * them, row-level security shows nothing. The setting ends with the transaction, so a pooled connection carries
 * nothing over to its next user.
 */
@Component
public class Tenant {

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;

    Tenant(JdbcClient jdbc, TransactionTemplate transaction) {
        this.jdbc = jdbc;
        this.transaction = transaction;
    }

    public <T> T in(UUID workspace, Supplier<T> work) {
        return with("pod.workspace", workspace, work);
    }

    public void run(UUID workspace, Runnable work) {
        in(workspace, () -> {
            work.run();
            return null;
        });
    }

    /** Sees only the account's own memberships and the names of those workspaces. */
    public <T> T asAccount(UUID account, Supplier<T> work) {
        return with("pod.account", account, work);
    }

    private <T> T with(String setting, UUID value, Supplier<T> work) {
        return transaction.execute(status -> {
            jdbc.sql("SELECT set_config(?, ?, true)").params(setting, value.toString()).query(String.class).single();
            return work.get();
        });
    }
}
