package io.proofofdeletion.sample.tickets;

import io.proofofdeletion.sample.search.SearchService;
import io.proofofdeletion.sample.search.SupportSearch;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class SupportController {

    private final SupportSearch search;

    SupportController(SupportSearch search) {
        this.search = search;
    }

    @GetMapping("/api/search")
    SearchService.Answer search(@RequestParam("q") String question,
                                @RequestParam(defaultValue = "true") boolean cache) {
        return search.search(question, cache);
    }
}
