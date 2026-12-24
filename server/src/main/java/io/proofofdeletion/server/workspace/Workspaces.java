package io.proofofdeletion.server.workspace;

import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.db.Tenant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Membership and the audit log. */
@Component
public class Workspaces {

    private final JdbcClient jdbc;
    private final Tenant tenant;

    Workspaces(JdbcClient jdbc, Tenant tenant) {
        this.jdbc = jdbc;
        this.tenant = tenant;
    }

    public UUID create(UUID owner, String name) {
        var id = UUID.randomUUID();
        String chosen = name == null || name.isBlank() ? "My workspace" : name.strip();
        tenant.run(id, () -> {
            jdbc.sql("INSERT INTO workspace (id, name) VALUES (?, ?)").params(id, chosen).update();
            jdbc.sql("INSERT INTO member (workspace_id, account_id, role) VALUES (?, ?, 'OWNER')")
                    .params(id, owner).update();
            audit(id, owner, "workspace.create", chosen);
        });
        return id;
    }

    /**
     * Refuses unless the account holds at least this role. Someone who is not a member is told the workspace does
     * not exist, so that its ID reveals nothing.
     */
    public Role require(UUID workspace, UUID account, Role atLeast) {
        Role role = tenant.in(workspace, () -> jdbc
                .sql("SELECT role FROM member WHERE workspace_id = ? AND account_id = ?")
                .params(workspace, account).query(String.class).optional().map(Role::valueOf)
                .orElseThrow(ApiException::notFound));
        if (role.compareTo(atLeast) < 0) {
            throw ApiException.forbidden("Your role (" + role.name().toLowerCase() + ") does not allow this");
        }
        return role;
    }

    /** Call inside the workspace's transaction, so that the entry stands or falls with the change. */
    public void audit(UUID workspace, UUID account, String action, String detail) {
        jdbc.sql("INSERT INTO audit_log (workspace_id, account_id, action, detail) VALUES (?, ?, ?, ?)")
                .params(workspace, account, action, detail).update();
    }
}
