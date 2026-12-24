package io.proofofdeletion.guard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

class GuardTest {

    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18-alpine");
    private static DeletionLedger ledger;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        ledger = new DeletionLedger(source(POSTGRES.getJdbcUrl()));
        ledger.createTable();
        ledger.createTable();   // a second start of the app
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    private static PGSimpleDataSource source(String url) {
        var source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(POSTGRES.getUsername());
        source.setPassword(POSTGRES.getPassword());
        return source;
    }

    @Test
    void aWriteForAnErasedUserIsUndone() {
        var store = new ArrayList<String>();
        var checked = new CheckedWrite(ledger);

        assertThat(checked.write("ann", () -> store.add("ann"), () -> store.remove("ann"))).isTrue();
        // The deletion lands while the write is under way.
        assertThat(checked.write("bob", () -> {
            ledger.record("bob");
            store.add("bob");
        }, () -> store.remove("bob"))).isFalse();

        assertThat(store).containsExactly("ann");
    }

    @Test
    void aWriteIsUndoneIfTheLedgerCannotAnswer() {
        var away = new CheckedWrite(new DeletionLedger(source("jdbc:postgresql://127.0.0.1:1/nothing")));
        var store = new ArrayList<String>();

        assertThatThrownBy(() -> away.write("cat", () -> store.add("cat"), () -> store.remove("cat")))
                .isInstanceOf(DeletionLedger.Unavailable.class);
        assertThat(store).isEmpty();
    }

    @Test
    void aReplayedEventRemovesAndAHeldUserIsLeftAlone() {
        ledger.record("dee");
        ledger.record("eve");
        ledger.record("eve");   // told twice
        var done = new ArrayList<String>();
        var filter = new ConsumerFilter(ledger, "eve"::equals);

        for (String user : List.of("dee", "eve", "fay")) {
            filter.handle(user, () -> done.add("wrote " + user), () -> done.add("removed " + user));
        }

        assertThat(done).containsExactly("removed dee", "wrote fay");
    }

    @Test
    void theRestoreGateNamesEveryoneErasedButNotHeld() {
        ledger.record("gil", "{\"ticket\": 7}");
        ledger.record("hal");
        var removed = new ArrayList<String>();

        new RestoreGate(ledger, "hal"::equals).apply(removed::addAll);

        assertThat(removed).contains("gil").doesNotContain("hal");
        assertThat(ledger.details("gil")).contains("{\"ticket\": 7}");
        assertThat(ledger.details("hal")).isEmpty();
    }

    /** An app that already keys its ledger by uuid or number can keep doing so. */
    @Test
    void theIdColumnMayBeOfAnotherType() throws Exception {
        try (var connection = source(POSTGRES.getJdbcUrl()).getConnection();
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA typed");
            statement.execute("CREATE TABLE typed.deletion_ledger (subject_id bigint PRIMARY KEY, "
                    + "erased_at timestamptz NOT NULL DEFAULT now(), details jsonb)");
        }
        var source = source(POSTGRES.getJdbcUrl());
        source.setCurrentSchema("typed");
        var numbered = new DeletionLedger(source);

        numbered.record("42");

        assertThat(numbered.isErased("42")).isTrue();
        assertThat(numbered.everyone()).containsExactly("42");
    }
}
