package io.proofofdeletion.server.ci;

import java.util.Optional;
import java.util.UUID;

import io.proofofdeletion.server.Crypto;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Looks up a CI token. It stops working if whoever made it may no longer run tests. */
@Component
public class CiTokens {

    public record Identity(UUID tokenId, UUID workspaceId, UUID environmentId, UUID createdBy) {
    }

    private final JdbcClient jdbc;

    CiTokens(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Identity> find(String token) {
        return jdbc.sql("SELECT token_id, workspace_id, environment_id, created_by FROM pod_ci_token(?)")
                .param(Crypto.sha256Hex(token))
                .query((rs, row) -> new Identity(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getObject(4, UUID.class)))
                .optional();
    }
}
