package io.proofofdeletion.sample.search;

import java.util.List;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.Artifacts;
import io.proofofdeletion.sample.guard.DeletionLedger;
import org.springframework.stereotype.Service;

/**
 * The support desk's AI search, across every user's tickets, with answers cached by question. A cached answer can
 * hold several users' text under a key that names none of them.
 */
@Service
public class SupportSearch {

    private final AnswerCache cache;
    private final VectorStore vectors;
    private final ModelClient model;
    private final DeletionLedger ledger;
    private final Artifacts artifacts;
    private final PodProperties properties;

    SupportSearch(AnswerCache cache, VectorStore vectors, ModelClient model, DeletionLedger ledger,
                  Artifacts artifacts, PodProperties properties) {
        this.cache = cache;
        this.vectors = vectors;
        this.model = model;
        this.ledger = ledger;
        this.artifacts = artifacts;
        this.properties = properties;
    }

    public SearchService.Answer search(String question, boolean useCache) {
        if (useCache) {
            var cached = cache.getShared(question);
            if (cached.isPresent()) {
                return new SearchService.Answer(cached.get(), true);
            }
        }
        var retrieved = vectors.searchAll(model.embed(question)).stream()
                .filter(passage -> !(properties.uses("ledger-filter") && ledger.isErased(passage.userId())))
                .toList();
        List<String> answer = model.compose(question,
                retrieved.stream().map(VectorStore.Passage::text).toList());
        if (!useCache) {
            return new SearchService.Answer(answer, false);
        }
        String name = cache.putShared(question, answer);
        if (properties.guarded()) {
            // Recorded before the check: a deletion that lands after the check finds it here.
            retrieved.forEach(passage -> artifacts.record(passage.userId(), "redis", name, "support search"));
            if (properties.uses("write-then-check")
                    && retrieved.stream().anyMatch(passage -> ledger.isErased(passage.userId()))) {
                cache.deleteShared(name);
                return new SearchService.Answer(List.of(), false);
            }
        }
        return new SearchService.Answer(answer, false);
    }
}
