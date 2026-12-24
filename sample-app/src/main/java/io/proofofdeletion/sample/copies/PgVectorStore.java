package io.proofofdeletion.sample.copies;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;

/** Embeddings in a pgvector table of the app's own database. */
class PgVectorStore implements CopyStore {

    private final JdbcClient jdbc;

    PgVectorStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public String name() {
        return "pgvector";
    }

    @Override
    public void delete(UUID userId) {
        jdbc.sql("DELETE FROM ticket_embedding WHERE user_id = ?").param(userId).update();
    }

    @Override
    public long count(UUID userId) {
        return jdbc.sql("SELECT count(*) FROM ticket_embedding WHERE user_id = ?").param(userId)
                .query(Long.class).single();
    }
}
