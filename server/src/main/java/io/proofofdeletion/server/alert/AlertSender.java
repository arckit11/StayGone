package io.proofofdeletion.server.alert;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import io.proofofdeletion.server.ServerProperties;
import io.proofofdeletion.server.db.Tenant;
import jakarta.annotation.PreDestroy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Posts each alert to its webhook until one attempt is accepted, waiting longer after each that is not, and gives up
 * after eight. A webhook may be sent the same alert twice.
 */
@Component
class AlertSender {

    private final AtomicBoolean sending = new AtomicBoolean();
    private final JdbcClient jdbc;
    private final Tenant tenant;
    private final ServerProperties properties;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)   // a redirect could lead where the check below forbids
            .build();

    AlertSender(JdbcClient jdbc, Tenant tenant, ServerProperties properties) {
        this.jdbc = jdbc;
        this.tenant = tenant;
        this.properties = properties;
    }

    /** On a thread of its own, one round at a time: a slow webhook must not hold up other scheduled work. */
    @Scheduled(fixedDelay = 2000)
    void sendSoon() {
        if (sending.compareAndSet(false, true)) {
            Thread.startVirtualThread(() -> {
                try {
                    send();
                } finally {
                    sending.set(false);
                }
            });
        }
    }

    private void send() {
        var due = jdbc.sql("SELECT alert_id, workspace_id FROM pod_due_alerts()")
                .query((rs, row) -> Map.entry(rs.getLong(1), rs.getObject(2, UUID.class)))
                .list();
        due.forEach(alert -> deliver(alert.getValue(), alert.getKey()));
    }

    private void deliver(UUID workspace, long id) {
        var found = tenant.in(workspace, () -> jdbc.sql("""
                        SELECT c.url, a.body::text FROM alert a JOIN alert_channel c ON c.id = a.channel_id
                         WHERE a.id = ? AND a.delivered_at IS NULL
                        """)
                .param(id).query((rs, row) -> Map.entry(rs.getString(1), rs.getString(2))).optional());
        if (found.isEmpty()) {
            return;
        }
        // Outside any transaction: a slow webhook must not hold a database connection.
        String error = post(found.get().getKey(), found.get().getValue());
        tenant.run(workspace, () -> jdbc.sql("""
                        UPDATE alert SET attempts = attempts + 1, last_error = ?,
                               delivered_at = CASE WHEN ?::boolean THEN now() END,
                               next_attempt_at = now() + make_interval(secs => 5 * power(2, attempts))
                         WHERE id = ?
                        """)
                .params(error, error == null, id).update());
    }

    /** @return null if the webhook took it */
    private String post(String url, String body) {
        try {
            var uri = URI.create(url);
            var refused = Webhooks.refusal(uri, properties.localAlerts());
            if (refused != null) {
                return refused;
            }
            var response = http.send(HttpRequest.newBuilder(uri)
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build(),
                    HttpResponse.BodyHandlers.discarding());
            return response.statusCode() < 300 ? null : "answered " + response.statusCode();
        } catch (IOException | IllegalArgumentException e) {
            return e.getClass().getSimpleName();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    @PreDestroy
    void close() {
        http.shutdownNow();
    }

    /** Where the server will and will not post to. */
    static final class Webhooks {

        /** Metadata services that are not on a link-local address: AWS over IPv6, and Alibaba. */
        private static final Set<InetAddress> METADATA = Set.of(literal("fd00:ec2::254"), literal("100.100.100.200"));

        private Webhooks() {
        }

        private static InetAddress literal(String address) {
            try {
                return InetAddress.getByName(address);   // a literal address: nothing is looked up
            } catch (UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        }

        /**
         * The server makes this request on a user's say-so, so it must not reach what only the server can: itself, or
         * a cloud machine's metadata service. Private networks are allowed, since a self-hosted team's chat or
         * pager is often on one.
         */
        static String refusal(URI uri, boolean localAllowed) {
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getUserInfo() != null) {
                return "not a plain http or https address";
            }
            try {
                for (var address : InetAddress.getAllByName(uri.getHost())) {
                    if (address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()
                            || address.isLoopbackAddress() && !localAllowed || METADATA.contains(address)) {
                        return "that address is not allowed";
                    }
                }
            } catch (UnknownHostException e) {
                return "the host name is unknown";
            }
            return null;
        }
    }
}
