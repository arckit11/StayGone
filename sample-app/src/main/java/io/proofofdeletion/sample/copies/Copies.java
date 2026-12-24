package io.proofofdeletion.sample.copies;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.search.VectorStore;
import jakarta.annotation.PreDestroy;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Every store this deployment copies ticket text into: Qdrant, and whichever others it names. */
@Component
public class Copies {

    private final List<CopyStore> stores = new ArrayList<>();

    Copies(PodProperties properties, VectorStore vectors, JdbcClient jdbc) {
        stores.add(new CopyStore() {
            @Override
            public String name() {
                return "vectors";
            }

            @Override
            public void delete(UUID userId) {
                vectors.delete(userId);
            }

            @Override
            public long count(UUID userId) {
                return vectors.count(userId);
            }
        });
        var chosen = properties.stores();
        if (chosen.contains("pgvector")) {
            stores.add(new PgVectorStore(jdbc));
        }
        if (chosen.contains("elasticsearch")) {
            stores.add(new SearchIndex(client(properties.elasticsearchUrl())));
        }
        if (chosen.contains("mongodb")) {
            stores.add(new DocumentHistory(properties.mongoUrl()));
        }
        if (chosen.contains("s3")) {
            stores.add(new ObjectFiles(properties.s3Url()));
        }
        if (chosen.contains("chroma")) {
            stores.add(new ChromaStore(client(properties.chromaUrl())));
        }
    }

    public List<CopyStore> all() {
        return stores;
    }

    /** Every outside call gets a time limit, in every mode. */
    private static RestClient client(String baseUrl) {
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                .build());
        factory.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    @PreDestroy
    void close() throws Exception {
        for (var store : stores) {
            if (store instanceof AutoCloseable closeable) {
                closeable.close();
            }
        }
    }
}
