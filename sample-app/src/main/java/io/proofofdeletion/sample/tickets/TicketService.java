package io.proofofdeletion.sample.tickets;

import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.DeletionLedger;
import io.proofofdeletion.sample.guard.SubjectKeys;
import io.proofofdeletion.sample.outbox.Outbox;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

@Service
public class TicketService {

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final Outbox outbox;
    private final SubjectKeys keys;
    private final DeletionLedger ledger;
    private final JsonMapper json;
    private final PodProperties properties;

    TicketService(JdbcClient jdbc, TransactionTemplate transaction, Outbox outbox, SubjectKeys keys,
                  DeletionLedger ledger, JsonMapper json, PodProperties properties) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.outbox = outbox;
        this.keys = keys;
        this.ledger = ledger;
        this.json = json;
        this.properties = properties;
    }

    public UUID createUser(String name, String email, String phone) {
        var id = UUID.randomUUID();
        if (properties.guarded()) {
            keys.create(id);
        }
        jdbc.sql("INSERT INTO users (id, name, email, phone) VALUES (?, ?, ?, ?)")
                .params(id, name, email, phone).update();
        return id;
    }

    public UUID createTicket(UUID userId, String subject, String body) {
        if (properties.guarded() && ledger.isErased(userId)) {
            throw new ResponseStatusException(HttpStatus.GONE, "This user has been erased");
        }
        var id = UUID.randomUUID();
        String event = event(userId, id, Map.of("subject", subject, "body", body));
        transaction.executeWithoutResult(status -> {
            jdbc.sql("INSERT INTO tickets (id, user_id, subject, body) VALUES (?, ?, ?, ?)")
                    .params(id, userId, subject, body).update();
            outbox.append(userId, event);
        });
        return id;
    }

    /** The event carries the text. In guarded mode it is sealed with the user's key, in the outbox too. */
    private String event(UUID userId, UUID ticketId, Map<String, String> data) {
        String content = json.writeValueAsString(data);
        var envelope = Map.of("type", "ticket.created", "userId", userId.toString(), "ticketId", ticketId.toString());
        var event = new java.util.LinkedHashMap<String, Object>(envelope);
        if (properties.guarded()) {
            event.put("sealed", keys.seal(userId, content));
        } else {
            event.put("data", data);
        }
        return json.writeValueAsString(event);
    }
}
