package io.proofofdeletion.runner;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;

/** The indexer's position in the topic, and resetting it to replay old events. */
public class KafkaControl implements AutoCloseable {

    public static final String TOPIC = "tickets";
    public static final String GROUP = "indexer";

    private final Admin admin;

    public KafkaControl(String bootstrapServers) {
        admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers));
    }

    Admin admin() {
        return admin;
    }

    /** How many events the indexer has still to deal with. */
    public long lag() {
        try {
            var end = offsets(OffsetSpec.latest());
            var committed = committed();
            return end.entrySet().stream()
                    .mapToLong(partition -> partition.getValue() - committed.getOrDefault(partition.getKey(), 0L))
                    .sum();
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Sends the stopped indexer back to the start of the topic. */
    public void rewind() {
        try {
            var earliest = offsets(OffsetSpec.earliest()).entrySet().stream().collect(Collectors.toMap(
                    Map.Entry::getKey, partition -> new OffsetAndMetadata(partition.getValue())));
            admin.alterConsumerGroupOffsets(GROUP, earliest).all().get();
        } catch (ExecutionException e) {
            throw new IllegalStateException("Could not reset the consumer group", e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private Map<TopicPartition, Long> offsets(OffsetSpec spec) throws ExecutionException, InterruptedException {
        var partitions = admin.describeTopics(List.of(TOPIC)).allTopicNames().get().get(TOPIC).partitions()
                .stream()
                .collect(Collectors.toMap(p -> new TopicPartition(TOPIC, p.partition()), p -> spec));
        var offsets = new HashMap<TopicPartition, Long>();
        admin.listOffsets(partitions).all().get()
                .forEach((partition, info) -> offsets.put(partition, info.offset()));
        return offsets;
    }

    private Map<TopicPartition, Long> committed() throws ExecutionException, InterruptedException {
        var committed = new HashMap<TopicPartition, Long>();
        admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get().forEach((partition, offset) -> {
            if (offset != null) {
                committed.put(partition, offset.offset());
            }
        });
        return committed;
    }

    @Override
    public void close() {
        admin.close();
    }
}
