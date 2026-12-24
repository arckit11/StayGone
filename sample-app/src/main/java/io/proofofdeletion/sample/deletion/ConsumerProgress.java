package io.proofofdeletion.sample.deletion;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

import io.proofofdeletion.sample.outbox.Outbox;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/** Where the topic ends, and whether the indexer has passed a given point. */
@Component
public class ConsumerProgress {

    private static final String GROUP = "indexer";
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final Admin admin;

    ConsumerProgress(KafkaAdmin kafkaAdmin) {
        var config = new HashMap<>(kafkaAdmin.getConfigurationProperties());
        config.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, (int) TIMEOUT.toMillis());
        config.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) TIMEOUT.toMillis());
        admin = Admin.create(config);
    }

    public Map<Integer, Long> endOffsets() {
        var partitions = get(admin.describeTopics(java.util.List.of(Outbox.TOPIC)).allTopicNames())
                .get(Outbox.TOPIC).partitions().stream()
                .collect(Collectors.toMap(p -> new TopicPartition(Outbox.TOPIC, p.partition()),
                        p -> OffsetSpec.latest()));
        var offsets = new HashMap<Integer, Long>();
        get(admin.listOffsets(partitions).all())
                .forEach((partition, info) -> offsets.put(partition.partition(), info.offset()));
        return offsets;
    }

    public boolean passed(Map<Integer, Long> positions) {
        var committed = get(admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata());
        return positions.entrySet().stream().allMatch(position -> {
            var offset = committed.get(new TopicPartition(Outbox.TOPIC, position.getKey()));
            return position.getValue() == 0 || (offset != null && offset.offset() >= position.getValue());
        });
    }

    private static <T> T get(org.apache.kafka.common.KafkaFuture<T> future) {
        try {
            return future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("Kafka did not answer", e);
        }
    }

    @PreDestroy
    void close() {
        admin.close(TIMEOUT);
    }
}
