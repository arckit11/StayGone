package io.proofofdeletion.sample.search;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cached answers. A user's own searches are one Redis hash per user. Answers to support-desk searches, which span
 * users, are one shared hash, so finding one user's data in them again needs a record of who went into each.
 */
@Component
public class AnswerCache {

    private final StringRedisTemplate redis;
    private final JsonMapper json;
    private final PodProperties properties;

    AnswerCache(StringRedisTemplate redis, JsonMapper json, PodProperties properties) {
        this.redis = redis;
        this.json = json;
        this.properties = properties;
    }

    public Optional<List<String>> get(UUID userId, String question) {
        return Optional.ofNullable((String) redis.opsForHash().get(key(userId), field(question)))
                .map(value -> json.readValue(value, new TypeReference<List<String>>() { }));
    }

    public void put(UUID userId, String question, List<String> answer) {
        redis.opsForHash().put(key(userId), field(question), json.writeValueAsString(answer));
        redis.expire(key(userId), properties.cacheTtl());
    }

    public void delete(UUID userId) {
        redis.delete(key(userId));
    }

    public boolean holds(UUID userId) {
        return redis.hasKey(key(userId));
    }

    private static final String SHARED = "answers:shared";

    public Optional<List<String>> getShared(String question) {
        return Optional.ofNullable((String) redis.opsForHash().get(SHARED, field(question)))
                .map(value -> json.readValue(value, new TypeReference<List<String>>() { }));
    }

    /** @return the name the answer is stored under */
    public String putShared(String question, List<String> answer) {
        redis.opsForHash().put(SHARED, field(question), json.writeValueAsString(answer));
        redis.expire(SHARED, properties.cacheTtl());
        return field(question);
    }

    public void deleteShared(String name) {
        redis.opsForHash().delete(SHARED, name);
    }

    public boolean holdsShared(String name) {
        return redis.opsForHash().hasKey(SHARED, name);
    }

    private static String key(UUID userId) {
        return "answers:" + userId;
    }

    private static String field(String question) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(question.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
