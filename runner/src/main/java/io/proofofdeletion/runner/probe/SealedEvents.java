package io.proofofdeletion.runner.probe;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import io.proofofdeletion.runner.Http;
import tools.jackson.databind.JsonNode;

/**
 * Opens sealed event payloads the way an attacker holding the copy and the key database would: with whatever keys
 * still exist. Without this, an encrypted copy of a user's data would look to a probe like no copy at all.
 */
public class SealedEvents {

    private final String guardDbUrl;
    private final String dbUser;
    private final String dbPassword;
    private final byte[] masterKey;

    public SealedEvents(String guardDbUrl, String dbUser, String dbPassword, String masterKey) {
        this.guardDbUrl = guardDbUrl;
        this.dbUser = dbUser;
        this.dbPassword = dbPassword;
        this.masterKey = Base64.getDecoder().decode(masterKey);
    }

    private SealedEvents() {
        this.guardDbUrl = null;
        this.dbUser = null;
        this.dbPassword = null;
        this.masterKey = null;
    }

    /** For an app that seals nothing this runner could open. */
    public static SealedEvents none() {
        return new SealedEvents();
    }

    /** Reads the keys that exist now; the result opens payloads with them. */
    Opener opener() {
        var keys = new HashMap<String, byte[]>();
        if (guardDbUrl == null) {
            return new Opener(null, keys);
        }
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
        return new Opener(masterKey, keys);
    }

    record Opener(byte[] masterKey, Map<String, byte[]> keys) {

        /** The plain text of a sealed event, or "" if this is not one or its key is gone. */
        String open(String payload) {
            if (payload == null || !payload.contains("\"sealed\"")) {
                return "";
            }
            JsonNode event = Http.JSON.readTree(payload);
            String user = event.path("userId").asString("");
            byte[] wrapped = keys.get(user);
            if (event.path("sealed").isMissingNode() || wrapped == null) {
                return "";
            }
            byte[] key = decrypt(masterKey, user, wrapped);
            return new String(decrypt(key, user, Base64.getDecoder().decode(event.path("sealed").asString())),
                    StandardCharsets.UTF_8);
        }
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
