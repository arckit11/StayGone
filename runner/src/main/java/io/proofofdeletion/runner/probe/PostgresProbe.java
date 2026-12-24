package io.proofofdeletion.runner.probe;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.Markers;

/**
 * Every row of a set of tables, as text. It needs to know nothing about the schema. One database is read as up to
 * three stores, so that a finding says which: its ordinary tables, its vector tables and its dead-letter table.
 */
public class PostgresProbe implements Probe {

    /** Every table that is not PostgreSQL's own, in whatever schema. */
    private static final String ALL = """
            SELECT CASE WHEN schemaname = 'public' THEN format('%I', tablename)
                        ELSE format('%I.%I', schemaname, tablename) END
              FROM pg_tables WHERE schemaname <> 'information_schema' AND schemaname NOT LIKE 'pg\\_%'""";
    private static final String PUBLIC = "SELECT format('%I', tablename) FROM pg_tables WHERE schemaname = 'public'";
    private static final String WITH_VECTORS = """
            SELECT table_name FROM information_schema.columns WHERE table_schema = 'public' AND udt_name = 'vector'""";
    private static final String DEAD_LETTERS = "dead_letter";

    private final String store;
    private final String url;
    private final String user;
    private final String password;
    private final String tables;
    private final SealedEvents sealed;

    private PostgresProbe(String store, String url, String user, String password, String tables,
                          SealedEvents sealed) {
        this.sealed = sealed;
        this.store = store;
        this.url = url;
        this.user = user;
        this.password = password;
        this.tables = tables;
    }

    public static PostgresProbe everything(String store, String url, String user, String password,
                                           SealedEvents sealed) {
        return new PostgresProbe(store, url, user, password, ALL, sealed);
    }

    /** The ordinary tables: not those the two probes below read. */
    public static PostgresProbe records(String url, String user, String password, SealedEvents sealed) {
        return new PostgresProbe("postgres", url, user, password,
                PUBLIC + " AND tablename <> '" + DEAD_LETTERS + "' AND tablename NOT IN (" + WITH_VECTORS + ")",
                sealed);
    }

    public static PostgresProbe pgVector(String url, String user, String password, SealedEvents sealed) {
        return new PostgresProbe("pgvector", url, user, password, WITH_VECTORS, sealed);
    }

    public static PostgresProbe deadLetters(String url, String user, String password, SealedEvents sealed) {
        return new PostgresProbe("dead-letter", url, user, password,
                PUBLIC + " AND tablename = '" + DEAD_LETTERS + "'", sealed);
    }

    @Override
    public String store() {
        return store;
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        var opener = sealed.opener();
        try (var connection = DriverManager.getConnection(url, user, password)) {
            for (String table : tables(connection)) {
                try (var statement = connection.createStatement();
                     // An event waiting in a table may be sealed: its payload is opened and searched too.
                     var rows = statement.executeQuery(
                             "SELECT t::text, to_jsonb(t) ->> 'payload' FROM " + table + " t")) {
                    while (rows.next()) {
                        String row = rows.getString(1);
                        Probe.file(found, markers, row + " " + opener.open(rows.getString(2)),
                                Probe.record("table " + table, row));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read " + store, e);
        }
        return found;
    }

    private List<String> tables(Connection connection) throws SQLException {
        var names = new ArrayList<String>();
        try (var statement = connection.createStatement(); var result = statement.executeQuery(tables)) {
            while (result.next()) {
                names.add(result.getString(1));
            }
        }
        return names;
    }
}
