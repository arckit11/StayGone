package io.proofofdeletion.server.agent;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Who a runner is, looked up before its workspace is known. */
@Component
public class Runners {

    public record Identity(UUID runnerId, UUID workspaceId, UUID environmentId, String publicKey) {
    }

    private final JdbcClient jdbc;

    Runners(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Identity> find(UUID runner) {
        return jdbc.sql("SELECT workspace_id, environment_id, public_key FROM pod_runner_identity(?)")
                .param(runner)
                .query((rs, row) -> new Identity(runner, rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3)))
                .optional();
    }
}
