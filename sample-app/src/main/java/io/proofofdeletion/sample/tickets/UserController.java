package io.proofofdeletion.sample.tickets;

import java.util.Map;
import java.util.UUID;

import io.proofofdeletion.sample.search.SearchService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/users")
class UserController {

    record NewUser(String name, String email, String phone) {
    }

    record NewTicket(String subject, String body) {
    }

    private final TicketService tickets;
    private final SearchService search;

    UserController(TicketService tickets, SearchService search) {
        this.tickets = tickets;
        this.search = search;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> createUser(@RequestBody NewUser user) {
        return Map.of("id", tickets.createUser(user.name(), user.email(), user.phone()));
    }

    @PostMapping("/{userId}/tickets")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, UUID> createTicket(@PathVariable UUID userId, @RequestBody NewTicket ticket) {
        return Map.of("id", tickets.createTicket(userId, ticket.subject(), ticket.body()));
    }

    @GetMapping("/{userId}/search")
    SearchService.Answer search(@PathVariable UUID userId, @RequestParam("q") String question) {
        return search.search(userId, question);
    }
}
