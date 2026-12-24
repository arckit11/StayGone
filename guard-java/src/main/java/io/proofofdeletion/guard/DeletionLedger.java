package io.proofofdeletion.guard;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * The IDs of erased users. It holds no name, email or other value.
 *
 * <p>Keep it in a PostgreSQL database of its own. A ledger that is restored along with the app's database forgets
 * exactly the deletions that the restore brings back.
 *
 * <p>IDs are passed as text and compared as whatever type the column is, so an existing {@code uuid} or
 * {@code bigint} column works too.
 */
public final class DeletionLedger {

    private static final String[] SCHEMA = {
            """
            CREATE TABLE IF NOT EXISTS deletion_ledger (
                subject_id text PRIMARY KEY,
                erased_at  timestamptz NOT NULL DEFAULT now(),
                details    jsonb
            )""",
            "CREATE INDEX IF NOT EXISTS deletion_ledger_erased ON deletion_ledger (erased_at)"};

    /** The ledger could not be read or written. Treat the user as possibly erased. */
    public static final class Unavailable extends RuntimeException {

        Unavailable(SQLException cause) {
            super("The deletion ledger cannot be reached: " + cause.getMessage(), cause);
        }
    }

    private interface Work<T> {
        T run(Connection connection) throws SQLException;
    }

    private final DataSource database;

    public DeletionLedger(DataSource database) {
        this.database = database;
    }

    /** Creates the table if there is none. Use your own migrations instead if you have them. */
    public void createTable() {
        with(connection -> {
            try (var statement = connection.createStatement()) {
                for (String sql : SCHEMA) {
                    statement.execute(sql);
                }
            }
            return null;
        });
    }

    /** Record a user <em>before</em> removing their data, so that no write can slip in behind the removal. */
    public void record(String subject) {
        record(subject, null);
    }

    /** @param details JSON of your own to keep with the entry, or null. The first record of a user stands. */
    public void record(String subject, String details) {
        with(connection -> {
            try (var statement = connection.prepareStatement(
                    "INSERT INTO deletion_ledger (subject_id, details) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
                statement.setObject(1, subject, Types.OTHER);
                if (details == null) {
                    statement.setNull(2, Types.OTHER);
                } else {
                    statement.setObject(2, details, Types.OTHER);
                }
                return statement.executeUpdate();
            }
        });
    }

    public boolean isErased(String subject) {
        return with(connection -> {
            try (var statement = subjectQuery(connection,
                    "SELECT 1 FROM deletion_ledger WHERE subject_id = ?", subject);
                 var rows = statement.executeQuery()) {
                return rows.next();
            }
        });
    }

    public boolean anyErased(Collection<String> subjects) {
        for (String subject : subjects) {
            if (isErased(subject)) {
                return true;
            }
        }
        return false;
    }

    public Optional<String> details(String subject) {
        return with(connection -> {
            try (var statement = subjectQuery(connection,
                    "SELECT details::text FROM deletion_ledger WHERE subject_id = ?", subject);
                 var rows = statement.executeQuery()) {
                return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
            }
        });
    }

    public List<String> everyone() {
        return with(connection -> {
            try (var statement = connection.prepareStatement("SELECT subject_id::text FROM deletion_ledger");
                 var rows = statement.executeQuery()) {
                return column(rows);
            }
        });
    }

    /** Those erased within this long, for sweeping again. */
    public List<String> erasedWithin(Duration window) {
        return with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT subject_id::text FROM deletion_ledger WHERE erased_at > now() - make_interval(secs => ?)
                    """)) {
                statement.setDouble(1, window.toSeconds());
                try (var rows = statement.executeQuery()) {
                    return column(rows);
                }
            }
        });
    }

    private static PreparedStatement subjectQuery(Connection connection, String sql, String subject)
            throws SQLException {
        var statement = connection.prepareStatement(sql);
        statement.setObject(1, subject, Types.OTHER);
        return statement;
    }

    private static List<String> column(ResultSet rows) throws SQLException {
        var values = new ArrayList<String>();
        while (rows.next()) {
            values.add(rows.getString(1));
        }
        return values;
    }

    private <T> T with(Work<T> work) {
        try (var connection = database.getConnection()) {
            return work.run(connection);
        } catch (SQLException e) {
            throw new Unavailable(e);
        }
    }
}
