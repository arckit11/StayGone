package io.proofofdeletion.server.alert;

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

    public void queue(UUID workspace, Map<String, Object> body) {
        jdbc.sql("""
                        INSERT INTO alert (workspace_id, channel_id, body)
                        SELECT workspace_id, id, ?::jsonb FROM alert_channel WHERE workspace_id = ?
                        """)
                .params(json.writeValueAsString(body), workspace)
                .update();
    }
}
