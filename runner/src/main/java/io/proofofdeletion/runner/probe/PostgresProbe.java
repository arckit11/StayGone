package io.proofofdeletion.runner.probe;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.Markers;

/** Every row of every table, as text. It needs to know nothing about the schema. */
public class PostgresProbe implements Probe {

    private final String store;
    private final String url;
    private final String user;
    private final String password;

    public PostgresProbe(String store, String url, String user, String password) {
        this.store = store;
        this.url = url;
        this.user = user;
        this.password = password;
    }

    @Override
    public String store() {
        return store;
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        try (var connection = DriverManager.getConnection(url, user, password)) {
            for (String table : tables(connection)) {
                try (var statement = connection.createStatement();
                     var rows = statement.executeQuery("SELECT t::text FROM \"" + table + "\" t")) {
                    while (rows.next()) {
                        String row = rows.getString(1);
                        Probe.file(found, markers, row, Probe.record("table " + table, row));
                    }
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read " + store, e);
        }
        return found;
    }

    private static List<String> tables(Connection connection) throws SQLException {
        var tables = new ArrayList<String>();
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = 'public'")) {
            while (result.next()) {
                tables.add(result.getString(1));
            }
        }
        return tables;
    }
}
