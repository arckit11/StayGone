package io.proofofdeletion.server.alert;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.server.ApiException;
import io.proofofdeletion.server.ServerProperties;
import io.proofofdeletion.server.auth.Account;
import io.proofofdeletion.server.db.Tenant;
import io.proofofdeletion.server.workspace.Role;
import io.proofofdeletion.server.workspace.Workspaces;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Where alerts go. Owners only: a webhook address is often itself the secret that lets one post there. */
@RestController
@RequestMapping("/api/workspaces/{workspace}")
class AlertChannelController {

    record Channel(UUID id, String url, Instant createdAt, int waiting, String lastError) {
    }

    record NewChannel(String url) {
    }

    record Events(List<String> events) {
    }

    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final Workspaces workspaces;
    private final ServerProperties properties;

    AlertChannelController(JdbcClient jdbc, Tenant tenant, Workspaces workspaces, ServerProperties properties) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.workspaces = workspaces;
        this.properties = properties;
    }

    @GetMapping("/alert-channels")
    List<Channel> list(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.OWNER);
        return tenant.in(workspace, () -> jdbc.sql("""
                        SELECT c.id, c.url, c.created_at,
                               (SELECT count(*) FROM alert a WHERE a.channel_id = c.id AND a.delivered_at IS NULL),
                               (SELECT a.last_error FROM alert a WHERE a.channel_id = c.id ORDER BY a.id DESC LIMIT 1)
                          FROM alert_channel c ORDER BY c.created_at
                        """)
                .query((rs, row) -> new Channel(rs.getObject(1, UUID.class), rs.getString(2),
                        rs.getTimestamp(3).toInstant(), rs.getInt(4), rs.getString(5)))
                .list());
    }

    @PostMapping("/alert-channels")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> add(@PathVariable UUID workspace, @AuthenticationPrincipal Account account,
                          @RequestBody NewChannel channel) {
        workspaces.require(workspace, account.id(), Role.OWNER);
        if (channel.url() == null || channel.url().length() > 500) {
            throw ApiException.badRequest("Give the webhook's address");
        }
        URI uri;
        try {
            uri = URI.create(channel.url().strip());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("That is not an address");
        }
        String refused = AlertSender.Webhooks.refusal(uri, properties.localAlerts());
        if (refused != null) {
            throw ApiException.badRequest("Cannot send there: " + refused);
        }
        var id = UUID.randomUUID();
        tenant.run(workspace, () -> {
            jdbc.sql("INSERT INTO alert_channel (id, workspace_id, url) VALUES (?, ?, ?)")
                    .params(id, workspace, uri.toString()).update();
            workspaces.audit(workspace, account.id(), "alert-channel.add", uri.getHost());
        });
        return Map.of("id", id);
    }

    @GetMapping("/alert-events")
    Events events(@PathVariable UUID workspace, @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.AUDITOR);
        return tenant.in(workspace, () -> new Events(List.of(jdbc
                .sql("SELECT alert_events FROM workspace WHERE id = ?").param(workspace).query(String.class).single()
                .split(","))));
    }

    /** Which kinds of thing the workspace's webhooks are told of. */
    @PutMapping("/alert-events")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void choose(@PathVariable UUID workspace, @AuthenticationPrincipal Account account, @RequestBody Events events) {
        workspaces.require(workspace, account.id(), Role.OWNER);
        if (events.events() == null || !Alerts.EVENTS.containsAll(events.events())) {
            throw ApiException.badRequest("The kinds of alert are " + String.join(", ", Alerts.EVENTS));
        }
        String chosen = String.join(",", Alerts.EVENTS.stream().filter(events.events()::contains).toList());
        tenant.run(workspace, () -> {
            jdbc.sql("UPDATE workspace SET alert_events = ? WHERE id = ?").params(chosen, workspace).update();
            workspaces.audit(workspace, account.id(), "alerts.choose", chosen);
        });
    }

    @DeleteMapping("/alert-channels/{channel}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable UUID workspace, @PathVariable UUID channel,
                @AuthenticationPrincipal Account account) {
        workspaces.require(workspace, account.id(), Role.OWNER);
        tenant.run(workspace, () -> {
            if (jdbc.sql("DELETE FROM alert_channel WHERE id = ?").param(channel).update() == 0) {
                throw ApiException.notFound();
            }
            workspaces.audit(workspace, account.id(), "alert-channel.remove", channel.toString());
        });
    }
}
