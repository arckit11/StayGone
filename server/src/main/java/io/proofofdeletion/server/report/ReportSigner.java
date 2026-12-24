package io.proofofdeletion.server.report;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import io.proofofdeletion.server.Crypto;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Signs reports with the server's key. Jobs are signed with it too, so a report is signed behind a prefix that no
 * job starts with: a signature for one can never pass for the other.
 */
@Component
class ReportSigner {

    private static final String PREFIX = "pod-report-1\n";

    private final JdbcClient jdbc;

    ReportSigner(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    String publicKey() {
        return jdbc.sql("SELECT public_key FROM server_key").query(String.class).single();
    }

    String sign(String report) {
        try {
            var key = Crypto.privateKey(jdbc.sql("SELECT private_key FROM server_key").query(String.class).single());
            return Crypto.sign(key, (PREFIX + report).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    boolean verify(String report, String signature) {
        return Crypto.verify(publicKey(), (PREFIX + report).getBytes(StandardCharsets.UTF_8), signature);
    }
}
