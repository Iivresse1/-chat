package com.iivresse.chat.messenger;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/messenger/conversations")
class ConversationsController {
    private final ConversationsService conversations;

    ConversationsController(ConversationsService conversations) {
        this.conversations = conversations;
    }

    @PostMapping
    ConversationsService.Summary open(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                      @RequestBody OpenConversation input) {
        if (input.userId() == null || !input.userId().matches("[!-~]{1,256}") || input.userId().equals(actor.userId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return conversations.open(actor.userId(), input.userId());
    }

    @GetMapping
    List<ConversationsService.Summary> list(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor) {
        return conversations.list(actor.userId());
    }

    @PostMapping("/{id}/messages")
    ConversationsService.Message send(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                      @PathVariable UUID id, @RequestBody SendMessage input) {
        String text = input.text();
        if (input.clientMessageId() == null || text == null || text.isBlank() || text.indexOf(0) >= 0
                || text.codePointCount(0, text.length()) > 4000) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return conversations.send(actor.userId(), id, input.clientMessageId(), text);
    }

    @GetMapping("/{id}/messages")
    ConversationsService.History history(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                         @PathVariable UUID id, @RequestParam(required = false) Long before,
                                         @RequestParam(required = false) Long after,
                                         @RequestParam(defaultValue = "50") int limit) {
        if ((before != null && (before < 1 || after != null)) || (after != null && after < 0)
                || limit < 1 || limit > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return conversations.history(actor.userId(), id, before, after, limit);
    }

    @PutMapping("/{id}/read")
    ConversationsService.ReadPosition read(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                           @PathVariable UUID id, @RequestBody ReadRequest input) {
        if (input.cursor() == null || input.cursor() < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return conversations.markRead(actor.userId(), id, input.cursor());
    }

    record ReadRequest(Long cursor) {}

    record SendMessage(@JsonProperty("client_message_id") UUID clientMessageId, String text) {}

    record OpenConversation(@JsonProperty("user_id") String userId) {}
}
