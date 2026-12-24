package io.proofofdeletion.runner.probe;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.proofofdeletion.runner.Markers;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * Every event still in Kafka, read the way an attacker with the broker and the key database would: sealed events
 * are opened with whatever keys still exist. One that cannot be opened holds nothing readable.
 */
public class KafkaProbe implements Probe {

    private final String bootstrapServers;
    private final SealedEvents sealed;

    public KafkaProbe(String bootstrapServers, SealedEvents sealed) {
        this.bootstrapServers = bootstrapServers;
        this.sealed = sealed;
    }

    @Override
    public String store() {
        return "kafka";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        var opener = sealed.opener();
        var config = Map.<String, Object>of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers,
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, false);
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            List<TopicPartition> partitions = consumer.listTopics().entrySet().stream()
                    .filter(topic -> !topic.getKey().startsWith("__"))
                    .flatMap(topic -> topic.getValue().stream())
                    .map(p -> new TopicPartition(p.topic(), p.partition()))
                    .toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var end = consumer.endOffsets(partitions);
            long giveUp = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (partitions.stream().anyMatch(p -> consumer.position(p) < end.get(p))) {
                if (System.nanoTime() > giveUp) {
                    throw new IllegalStateException("Could not read Kafka to the end");
                }
                for (var record : consumer.poll(Duration.ofMillis(200))) {
                    String opened = opener.open(record.value());
                    String location = "topic " + record.topic() + ", partition " + record.partition() + ", offset "
                            + record.offset() + (opened.isEmpty() ? "" : ", sealed with a key that still exists");
                    Probe.file(found, markers, record.key() + " " + record.value() + " " + opened,
                            Probe.record(location, ""));
                }
            }
        }
        return found;
    }
}
