package io.proofofdeletion.server.workspace;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Owners manage who is in the workspace. */
@RestController
@RequestMapping("/api/workspaces/{workspace}/members")
class MemberController {

    record Member(UUID accountId, String email, String role) {
    }

    record NewMember(String email, Role role) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;

    MemberController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
    }

    @GetMapping
    List<Member> list(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT a.id, a.email, m.role FROM member m JOIN account a ON a.id = m.account_id
                         WHERE m.workspace_id = ? ORDER BY a.email
                        """)
                .param(workspace)
                .query((rs, row) -> new Member(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3)))
                .list());
    }

    /** Adds someone who has already signed up. */
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    void add(@PathVariable UUID workspace, @AuthenticationPrincipal Account account, @RequestBody NewMember member) {
        workspaces.require(workspace, account.id(), Role.OWNER);
        if (member.email() == null || member.role() == null) {
            throw ApiException.badRequest("Give an email and a role");
        }
        String email = member.email().strip().toLowerCase(Locale.ROOT);
        UUID added = jdbc.sql("SELECT id FROM account WHERE email = ?").param(email).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.badRequest("Nobody has signed up with that address yet"));
        try {
            tenant.run(workspace, () -> {
                jdbc.sql("INSERT INTO member (workspace_id, account_id, role) VALUES (?, ?, ?)")
                        .params(workspace, added, member.role().name()).update();
                workspaces.audit(workspace, account.id(), "member.add", email + " as " + member.role());
            });
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("Already a member");
        }
    }

    @DeleteMapping("/{member}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable UUID workspace, @PathVariable UUID member,
                @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.OWNER);
        if (member.equals(account.id())) {
            throw ApiException.badRequest("You cannot remove yourself, so that a workspace keeps an owner");
        }
        tenant.run(workspace, () -> {
            if (jdbc.sql("DELETE FROM member WHERE workspace_id = ? AND account_id = ?")
                    .params(workspace, member).update() == 0) {
                throw ApiException.notFound();
            }
            workspaces.audit(workspace, account.id(), "member.remove", member.toString());
        });
    }
}
