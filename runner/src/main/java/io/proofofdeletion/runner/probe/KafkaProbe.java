package io.proofofdeletion.runner.probe;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import io.proofofdeletion.runner.Http;
import io.proofofdeletion.runner.Markers;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import tools.jackson.databind.JsonNode;

/**
 * Every event still in Kafka, read the way an attacker with the broker and the key database would: sealed events
 * are opened with whatever keys still exist. One that cannot be opened holds nothing readable.
 */
public class KafkaProbe implements Probe {

    private final String bootstrapServers;
    private final String guardDbUrl;
    private final String dbUser;
    private final String dbPassword;
    private final byte[] masterKey;

    public KafkaProbe(String bootstrapServers, String guardDbUrl, String dbUser, String dbPassword, String masterKey) {
        this.bootstrapServers = bootstrapServers;
        this.guardDbUrl = guardDbUrl;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
        this.masterKey = Base64.getDecoder().decode(masterKey);
    }

    @Override
    public String store() {
        return "kafka";
    }

    @Override
    public Map<Integer, Set<String>> read(Markers markers) {
        var found = Probe.empty();
        var keys = wrappedKeys();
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
                    String opened = opened(record.value(), keys);
                    String location = "topic " + record.topic() + ", partition " + record.partition() + ", offset "
                            + record.offset() + (opened.isEmpty() ? "" : ", sealed with a key that still exists");
                    Probe.file(found, markers, record.key() + " " + record.value() + " " + opened,
                            Probe.record(location, ""));
                }
            }
        }
        return found;
    }

    private String opened(String value, Map<String, byte[]> keys) {
        JsonNode event = Http.JSON.readTree(value);
        JsonNode sealed = event.path("sealed");
        String user = event.path("userId").asString("");
        byte[] wrapped = keys.get(user);
        if (sealed.isMissingNode() || wrapped == null) {
            return "";
        }
        byte[] key = decrypt(masterKey, user, wrapped);
        return new String(decrypt(key, user, Base64.getDecoder().decode(sealed.asString())), StandardCharsets.UTF_8);
    }

    private Map<String, byte[]> wrappedKeys() {
        var keys = new HashMap<String, byte[]>();
        try (var connection = DriverManager.getConnection(guardDbUrl, dbUser, dbPassword);
             var statement = connection.createStatement();
             var rows = statement.executeQuery(
                     "SELECT subject_id::text, wrapped_key FROM subject_key WHERE wrapped_key IS NOT NULL")) {
            while (rows.next()) {
                keys.put(rows.getString(1), rows.getBytes(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read the user keys", e);
        }
        return keys;
    }

    private static byte[] decrypt(byte[] key, String user, byte[] data) {
        var buffer = ByteBuffer.wrap(data);
        var iv = new byte[12];
        buffer.get(iv);
        var sealed = new byte[buffer.remaining()];
        buffer.get(sealed);
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(user.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(sealed);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
