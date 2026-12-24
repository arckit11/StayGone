package io.proofofdeletion.runner.connect;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AppConfigTest {

    private static final Path LISTMONK = Path.of("../examples/listmonk/pod.yaml");

    @TempDir
    Path directory;

    private AppConfig load(String yaml) throws IOException {
        var file = directory.resolve("pod.yaml");
        Files.writeString(file, yaml);
        return AppConfig.load(file, Map.of("TOKEN", "s3cret")::get);
    }

    private static final String SMALL = """
            name: shop
            app:
              url: http://127.0.0.1:1
              auth: {bearer: "${TOKEN}"}
              create:
                - {method: POST, path: /users, id: /id, body: {email: "{marker:email}@example.test"}}
              delete: {method: DELETE, path: "/users/{id}"}
            stores:
              - {type: postgres, url: "jdbc:postgresql://127.0.0.1/shop", user: shop, password: shop}
            """;

    @Test
    void theExampleInTheRepositoryLoadsAndCanRunEveryScenario() {
        var config = AppConfig.load(LISTMONK, name -> "token");

        assertThat(ConnectedRun.scenarios(config)).extracting(ConnectedRun.Scenario::number)
                .containsExactly(101, 102, 103);
        assertThat(config.keepFor()).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void passwordsComeFromTheEnvironment() throws IOException {
        assertThat(load(SMALL).app().auth().bearer()).isEqualTo("s3cret");
        assertThatThrownBy(() -> load(SMALL.replace("${TOKEN}", "${MISSING}")))
                .hasMessageContaining("MISSING is not set");
    }

    /** Ignoring a misspelt key could mean a store quietly not being read. */
    @Test
    void mistakesAreRefusedRatherThanIgnored() {
        assertThatThrownBy(() -> load(SMALL + "restor: {store: postgres}\n")).hasMessageContaining("restor");
        assertThatThrownBy(() -> load(SMALL.replace("id: /id, ", ""))).hasMessageContaining("needs id");
        assertThatThrownBy(() -> load(SMALL.replace("type: postgres", "type: mysql")))
                .hasMessageContaining("unknown store type");
        assertThatThrownBy(() -> load(SMALL.replace("delete:", "status: {path: \"/users/{id}\"}\n  delete:")))
                .hasMessageContaining("gone");
        assertThatThrownBy(() -> load(SMALL
                + "watch: {find: [{store: postgres, table: users, column: email}]}\n"))
                .hasMessageContaining("needs by");
    }
}
