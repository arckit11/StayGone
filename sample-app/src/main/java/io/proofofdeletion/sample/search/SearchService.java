package io.proofofdeletion.sample.search;

import java.util.List;
import java.util.UUID;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.DeletionLedger;
import org.springframework.stereotype.Service;

/** AI search over one user's tickets, returning the retrieved passages. */
@Service
public class SearchService {

    public record Answer(List<String> passages, boolean cached) {
    }

    private final AnswerCache cache;
    private final VectorStore vectors;
    private final ModelClient model;
    private final DeletionLedger ledger;
    private final PodProperties properties;

    SearchService(AnswerCache cache, VectorStore vectors, ModelClient model, DeletionLedger ledger,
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
        cache.put(userId, question, answer);
        // Write, then check. Checking before the write is not enough: the deletion can land in between.
        if (properties.uses("write-then-check") && erasedOrUnknown(userId)) {
            return new Answer(List.of(), false);
        }
        return new Answer(answer, false);
    }

    /** Removes what was just cached if the user has been erased, or if the ledger cannot say. */
    private boolean erasedOrUnknown(UUID userId) {
        boolean erased;
        try {
            erased = ledger.isErased(userId);
        } catch (RuntimeException e) {
            cache.delete(userId);
            throw e;
        }
        if (erased) {
            cache.delete(userId);
        }
        return erased;
    }
}
