package io.proofofdeletion.sample.search;

import java.util.List;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.Ledger;
import org.springframework.stereotype.Service;

/** AI search over one user's tickets, returning the retrieved passages. */
@Service
public class SearchService {

    public record Answer(List<String> passages, boolean cached) {
    }

    private final AnswerCache cache;
    private final VectorStore vectors;
    private final ModelClient model;
    private final Ledger ledger;
    private final PodProperties properties;

    SearchService(AnswerCache cache, VectorStore vectors, ModelClient model, Ledger ledger,
                  PodProperties properties) {
        this.cache = cache;
        this.vectors = vectors;
        this.model = model;
        this.ledger = ledger;
        this.properties = properties;
    }

    public Answer search(UUID userId, String question) {
        if (properties.uses("ledger-filter") && ledger.isErased(userId)) {
            return new Answer(List.of(), false);
        }
        var cached = cache.get(userId, question);
        if (cached.isPresent()) {
            return new Answer(cached.get(), true);
        }
        List<String> retrieved = vectors.search(userId, model.embed(question));
        List<String> answer = model.compose(question, retrieved);
        if (!properties.uses("write-then-check")) {
            cache.put(userId, question, answer);
            return new Answer(answer, false);
        }
        // Write, then check. Checking before the write is not enough: the deletion can land in between.
        boolean kept = ledger.checkedWrite(List.of(userId), () -> {
            cache.put(userId, question, answer);
            return userId;
        }, cache::delete);
        return new Answer(kept ? answer : List.of(), false);
    }
}
