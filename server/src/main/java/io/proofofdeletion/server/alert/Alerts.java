package io.proofofdeletion.server.alert;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Writes alerts down in the caller's transaction, one for each channel. They are sent afterwards. */
@Component
public class Alerts {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Alerts(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** The kinds a workspace can ask to be told of. */
    public static final List<String> EVENTS = List.of("user-returned", "run-broken", "runner-offline",
            "run-recovered");

    /** Queues nothing if the workspace has not asked for this kind of alert. */
    public void queue(UUID workspace, Map<String, Object> body) {
        jdbc.sql("""
                        INSERT INTO alert (workspace_id, channel_id, body)
                        SELECT c.workspace_id, c.id, ?::jsonb FROM alert_channel c
                          JOIN workspace w ON w.id = c.workspace_id
                         WHERE c.workspace_id = ? AND ? = ANY(string_to_array(w.alert_events, ','))
                        """)
                .params(json.writeValueAsString(body), workspace, body.get("kind"))
                .update();
    }
}
