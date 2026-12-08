package com.iivresse.chat.messenger;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/messenger")
class FriendsController {
    private final WebsiteAccounts website;
    private final FriendsService friends;

    FriendsController(WebsiteAccounts website, FriendsService friends) {
        this.website = website;
        this.friends = friends;
    }

    @PostMapping("/friend-requests")
    FriendsService.Application send(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                    @RequestAttribute(WebsiteSessionFilter.COOKIE_ATTRIBUTE) String cookie,
                                    @RequestBody SendApplication input) {
        String target = input.userId();
        if (target == null || !target.matches("[a-zA-Z0-9_-]{1,256}") || target.equals(actor.userId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }

        WebsiteAccounts.DirectoryUser user;
        try {
            user = website.user(target, cookie);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, exception);
        }
        if (user.status() != 200) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(user.status()));
        }
        return friends.send(actor, target, user.username());
    }

    @GetMapping("/friend-requests")
    FriendsService.Applications list(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor) {
        return friends.applications(actor.userId());
    }

    @PostMapping("/friend-requests/{id}/accept")
    FriendsService.Application accept(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                      @PathVariable UUID id) {
        return friends.decide(actor.userId(), id, FriendsService.Decision.ACCEPT);
    }

    @PostMapping("/friend-requests/{id}/reject")
    FriendsService.Application reject(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                                      @PathVariable UUID id) {
        return friends.decide(actor.userId(), id, FriendsService.Decision.REJECT);
    }

    @GetMapping("/friends")
    List<FriendsService.Contact> contacts(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor) {
        return friends.contacts(actor.userId());
    }

    record SendApplication(@JsonProperty("user_id") String userId) {}
}
