package com.iivresse.chat.messenger;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@RestController
@RequestMapping("/api/messenger")
class BlocksController {
    private final BlocksService blocks;
    private final WebsiteAccounts website;

    BlocksController(BlocksService blocks, WebsiteAccounts website) {
        this.blocks = blocks;
        this.website = website;
    }

    @GetMapping("/blocks")
    List<BlocksService.BlockedContact> list(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor) {
        return blocks.list(actor.userId());
    }

    @PutMapping("/blocks/{target}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void block(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
               @RequestAttribute(WebsiteSessionFilter.COOKIE_ATTRIBUTE) String cookie,
               @PathVariable String target) {
        validateTarget(actor, target);
        blocks.block(actor.userId(), target, website.requireUsername(target, cookie));
    }

    @DeleteMapping("/blocks/{target}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void unblock(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                 @PathVariable String target) {
        validateTarget(actor, target);
        blocks.unblock(actor.userId(), target);
    }

    @DeleteMapping("/friends/{target}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteFriend(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession actor,
                      @PathVariable String target) {
        validateTarget(actor, target);
        blocks.deleteFriend(actor.userId(), target);
    }

    private static void validateTarget(WebsiteSession actor, String target) {
        if (!target.matches("[a-zA-Z0-9_-]{1,256}") || target.equals(actor.userId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }
}
