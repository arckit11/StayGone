package io.proofofdeletion.sample.search;

import java.util.List;
import java.util.function.Supplier;

import io.proofofdeletion.sample.PodProperties;
import io.proofofdeletion.sample.guard.Artifacts;
import io.proofofdeletion.sample.guard.Ledger;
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
    private final Ledger ledger;
    private final Artifacts artifacts;
    private final PodProperties properties;

    SupportSearch(AnswerCache cache, VectorStore vectors, ModelClient model, Ledger ledger,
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
        if (!properties.guarded()) {
            cache.putShared(question, answer);
            return new SearchService.Answer(answer, false);
        }
        var users = retrieved.stream().map(VectorStore.Passage::userId).toList();
        Supplier<String> write = () -> {
            String name = cache.putShared(question, answer);
            // Recorded before the check: a deletion that lands after the check finds it here.
            users.forEach(user -> artifacts.record(user, "redis", name, "support search"));
            return name;
        };
        if (!properties.uses("write-then-check")) {
            write.get();
        } else if (!ledger.checkedWrite(users, write, cache::deleteShared)) {
            return new SearchService.Answer(List.of(), false);
        }
        return new SearchService.Answer(answer, false);
    }
}
