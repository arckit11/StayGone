package io.proofofdeletion.sample.copies;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import org.bson.Document;

/** Each ticket's history as a document in MongoDB. */
class DocumentHistory implements CopyStore, AutoCloseable {

    private final MongoClient client;
    private final MongoCollection<Document> history;

    DocumentHistory(String url) {
        client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(url))
                .applyToClusterSettings(cluster -> cluster.serverSelectionTimeout(3, TimeUnit.SECONDS))
                .applyToSocketSettings(socket -> socket.readTimeout(3, TimeUnit.SECONDS))
                .build());
        history = client.getDatabase("support").getCollection("ticket_history");
    }

    @Override
    public String name() {
        return "mongodb";
    }

    @Override
    public void delete(UUID userId) {
        history.deleteMany(Filters.eq("user_id", userId.toString()));
    }

    @Override
    public long count(UUID userId) {
        return history.countDocuments(Filters.eq("user_id", userId.toString()));
    }

    @Override
    public void close() {
        client.close();
    }
}
