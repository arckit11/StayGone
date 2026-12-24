package io.proofofdeletion.server.agent;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Base64;

import io.proofofdeletion.server.Crypto;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Signs jobs with the server's key, made on first start. A runner pins the public half when it registers. */
@Component
class JobSigner {

    private final JdbcClient jdbc;
    private String publicKey;
    private PrivateKey privateKey;

    JobSigner(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void loadOrCreate() throws GeneralSecurityException {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        jdbc.sql("INSERT INTO server_key (private_key, public_key) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
                        Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()))
                .update();
        var stored = jdbc.sql("SELECT private_key, public_key FROM server_key")
                .query((rs, row) -> new String[] {rs.getString(1), rs.getString(2)}).single();
        privateKey = Crypto.privateKey(stored[0]);
        publicKey = stored[1];
    }

    String publicKey() {
        return publicKey;
    }

    String sign(String job) {
        return Crypto.sign(privateKey, job.getBytes(StandardCharsets.UTF_8));
    }
}
