package io.proofofdeletion.runner.agent;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;

import io.proofofdeletion.runner.Http;

/** Outbound calls to the server, each signed with the runner's key. The server never calls in. */
class Server {

    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final Identity identity;
    private final PrivateKey key;

    Server(Identity identity) {
        this.identity = identity;
        try {
            key = KeyFactory.getInstance("Ed25519").generatePrivate(
                    new PKCS8EncodedKeySpec(Base64.getDecoder().decode(identity.privateKey())));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The saved key cannot be read; register again", e);
        }
    }

    /** @throws UncheckedIOException if the server cannot be reached */
    Http.Response post(String path, Object body) {
        byte[] bytes = Http.JSON.writeValueAsBytes(body);
        String time = Long.toString(System.currentTimeMillis());
        try {
            String signed = "POST\n" + path + "\n" + time + "\n" + Base64.getEncoder()
                    .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
            var signer = Signature.getInstance("Ed25519");
            signer.initSign(key);
            signer.update(signed.getBytes(StandardCharsets.UTF_8));
            var request = HttpRequest.newBuilder(URI.create(identity.server() + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Pod-Runner", identity.runnerId())
                    .header("X-Pod-Time", time)
                    .header("X-Pod-Signature", Base64.getEncoder().encodeToString(signer.sign()))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build();
            var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            return new Http.Response(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new UncheckedIOException("Server unreachable: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** True if the server signed exactly this text. */
    boolean signed(String text, String signature) {
        try {
            var verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(
                    new X509EncodedKeySpec(Base64.getDecoder().decode(identity.serverPublicKey()))));
            verifier.update(text.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(signature));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }
}
