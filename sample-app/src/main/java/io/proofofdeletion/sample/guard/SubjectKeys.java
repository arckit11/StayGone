package io.proofofdeletion.sample.guard;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import io.proofofdeletion.sample.PodProperties;
import org.springframework.stereotype.Component;

/**
 * One AES-256 key per user, for the personal fields in Kafka events. Destroying it makes that user's old events
 * unreadable, which matters because single events cannot be deleted from a topic.
 *
 * <p>Layout of both a wrapped key and a sealed payload: 12-byte IV, then AES-GCM ciphertext and tag, with the user
 * ID as additional authenticated data. The indexer reads the same layout.
 */
@Component
public class SubjectKeys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final GuardDatabase database;
    private final byte[] masterKey;

    SubjectKeys(GuardDatabase database, PodProperties properties) {
        this.database = database;
        this.masterKey = Base64.getDecoder().decode(properties.guard().masterKey());
    }

    public void create(UUID subject) {
        var key = new byte[32];
        RANDOM.nextBytes(key);
        database.jdbc().sql("INSERT INTO subject_key (subject_id, wrapped_key) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(subject, encrypt(masterKey, subject, key)).update();
    }

    /** @return base64 of the sealed text */
    public String seal(UUID subject, String plaintext) {
        byte[] wrapped = database.jdbc().sql("SELECT wrapped_key FROM subject_key WHERE subject_id = ?")
                .param(subject).query((rs, row) -> rs.getBytes(1)).optional().orElse(null);
        if (wrapped == null) {
            throw new IllegalStateException("No key for user " + subject + "; it may have been destroyed");
        }
        byte[] key = decrypt(masterKey, subject, wrapped);
        return Base64.getEncoder()
                .encodeToString(encrypt(key, subject, plaintext.getBytes(StandardCharsets.UTF_8)));
    }

    /** Keeps the row as a record that the key existed and when it went. */
    public void destroy(UUID subject) {
        database.jdbc().sql("""
                        UPDATE subject_key SET wrapped_key = NULL, destroyed_at = coalesce(destroyed_at, now())
                         WHERE subject_id = ?
                        """)
                .param(subject).update();
    }

    public boolean isReadable(UUID subject) {
        return database.jdbc()
                .sql("SELECT EXISTS (SELECT 1 FROM subject_key WHERE subject_id = ? AND wrapped_key IS NOT NULL)")
                .param(subject).query(Boolean.class).single();
    }

    private static byte[] encrypt(byte[] key, UUID subject, byte[] plaintext) {
        var iv = new byte[12];
        RANDOM.nextBytes(iv);
        byte[] sealed = cipher(Cipher.ENCRYPT_MODE, key, iv, subject, plaintext);
        return ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
    }

    private static byte[] decrypt(byte[] key, UUID subject, byte[] data) {
        var buffer = ByteBuffer.wrap(data);
        var iv = new byte[12];
        buffer.get(iv);
        var sealed = new byte[buffer.remaining()];
        buffer.get(sealed);
        return cipher(Cipher.DECRYPT_MODE, key, iv, subject, sealed);
    }

    private static byte[] cipher(int mode, byte[] key, byte[] iv, UUID subject, byte[] input) {
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            cipher.updateAAD(subject.toString().getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
