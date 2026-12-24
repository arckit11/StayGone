package io.proofofdeletion.sample.outbox;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.NewTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Publishes outbox rows oldest first and removes each once the broker acknowledges it. A crash in between sends it
 * again, so delivery is at least once. Adapted from Surge Seat.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);
    private static final long LOCK_KEY = 0x6F7574626F78L;   // "outbox"
    private static final int BATCH = 100;

    @Configuration(proxyBeanMethods = false)
    static class Topic {
        @Bean
        NewTopic ticketsTopic() {
            return new NewTopic(Outbox.TOPIC, 3, (short) 1);
        }
    }

    private record Pending(long id, String key, String payload) {
    }

    private final JdbcClient jdbc;
    private final TransactionTemplate transaction;
    private final KafkaTemplate<String, String> kafka;

    OutboxRelay(JdbcClient jdbc, TransactionTemplate transaction, KafkaTemplate<String, String> kafka) {
        this.jdbc = jdbc;
        this.transaction = transaction;
        this.kafka = kafka;
    }

    @Scheduled(fixedDelay = 100)
    void drain() {
        try {
            while (publishBatch() == BATCH) {
                // More are waiting.
            }
        } catch (RuntimeException e) {
            log.warn("Outbox relay failed, will retry: {}", e.toString());
        }
    }

    private int publishBatch() {
        return transaction.execute(status -> {
            boolean leader = jdbc.sql("SELECT pg_try_advisory_xact_lock(?)").param(LOCK_KEY)
                    .query(Boolean.class).single();
            return leader ? publish(nextBatch()) : 0;
        });
    }

    private List<Pending> nextBatch() {
        return jdbc.sql("SELECT id, user_id::text, payload FROM outbox_events ORDER BY id LIMIT ?")
                .param(BATCH)
                .query((rs, row) -> new Pending(rs.getLong(1), rs.getString(2), rs.getString(3)))
                .list();
    }

    /** Stops at the first failure, so that a later event is never published ahead of an earlier one. */
    private int publish(List<Pending> batch) {
        int published = 0;
        for (Pending event : batch) {
            try {
                kafka.send(Outbox.TOPIC, event.key(), event.payload()).get(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | TimeoutException | RuntimeException e) {
                log.warn("Kafka did not accept an event, will retry: {}", e.toString());
                break;
            }
            jdbc.sql("DELETE FROM outbox_events WHERE id = ?").param(event.id()).update();
            published++;
        }
        return published;
    }
}
