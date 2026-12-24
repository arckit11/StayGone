package io.proofofdeletion.server.run;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.proofofdeletion.server.db.Tenant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reading runs and their history. Every method is called inside the workspace's transaction. */
@Component
public class Runs {

    /** Marks an event the server itself added to an attempt, after all the runner's own. */
    static final int SERVER_SEQ = Integer.MAX_VALUE;

    public record Run(UUID id, UUID environmentId, int scenario, String mode, long seed, int users, int deletes,
                      String disabledGuards, String state, int attempt, Instant createdAt, Instant startedAt,
                      Instant finishedAt, JsonNode result, int number) {

        public boolean finished() {
            return !state.equals("QUEUED") && !state.equals("RUNNING");
        }
    }

    public record Event(long id, int attempt, int seq, String type, String store, String message, JsonNode data,
                        Instant at) {
    }

    public record Finding(int rule, String title, String store, int usersAffected, String cause, String fix,
                          JsonNode examples) {
    }

    private static final String COLUMNS = """
            id, environment_id, scenario, mode, seed, users, deletes, disabled_guards, state, attempt, created_at,
            started_at, finished_at, result::text, number
            """;

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Runs(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<Run> find(UUID id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM run WHERE id = ?").param(id)
                .query((rs, row) -> run(rs)).optional();
    }

    List<Run> latest(Optional<UUID> environment) {
        String where = environment.isPresent() ? " WHERE environment_id = ?" : "";
        var query = jdbc.sql("SELECT " + COLUMNS + " FROM run" + where + " ORDER BY created_at DESC LIMIT 50");
        environment.ifPresent(query::param);
        return query.query((rs, row) -> run(rs)).list();
    }

    List<Event> eventsAfter(UUID run, long after) {
        return jdbc.sql("""
                        SELECT id, attempt, seq, type, store, message, data::text, at FROM run_event
                         WHERE run_id = ? AND id > ? ORDER BY id LIMIT 1000
                        """)
                .params(run, after)
                .query((rs, row) -> new Event(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), tree(rs.getString(7)), rs.getTimestamp(8).toInstant()))
                .list();
    }

    public List<Finding> findings(UUID run) {
        return jdbc.sql("""
                        SELECT rule, title, store, users_affected, cause, fix, examples::text FROM finding
                         WHERE run_id = ? ORDER BY rule, store
                        """)
                .param(run)
                .query((rs, row) -> new Finding(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getString(5), rs.getString(6), tree(rs.getString(7))))
                .list();
    }

    /** Adds an event unless it is already there, so a runner may send it as often as it needs to. */
    public void addEvent(UUID workspace, UUID run, int attempt, int seq, String type, String store, String message,
                         String data, Instant at) {
        jdbc.sql("""
                        INSERT INTO run_event (run_id, attempt, seq, run_created_at, workspace_id, type, store,
                                               message, data, at)
                        SELECT r.id, ?, ?, r.created_at, ?, ?, ?, ?, ?::jsonb, ? FROM run r WHERE r.id = ?
                        ON CONFLICT DO NOTHING
                        """)
                .params(attempt, seq, workspace, type, store, message, data, Timestamp.from(at), run)
                .update();
    }

    private Run run(ResultSet rs) throws SQLException {
        return new Run(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getString(4),
                rs.getLong(5), rs.getInt(6), rs.getInt(7), rs.getString(8), rs.getString(9), rs.getInt(10),
                instant(rs, 11), instant(rs, 12), instant(rs, 13), tree(rs.getString(14)), rs.getInt(15));
    }

    private static Instant instant(ResultSet rs, int column) throws SQLException {
        var value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private JsonNode tree(String text) {
        return text == null ? null : json.readTree(text);
    }
}
