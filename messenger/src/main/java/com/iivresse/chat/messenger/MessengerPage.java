package com.iivresse.chat.messenger;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
final class MessengerPage {
    @GetMapping("/messenger")
    String redirect() {
        return "redirect:/messenger/";
    }

    @GetMapping("/messenger/")
    String page() {
        return "forward:/messenger/index.html";
    }
}
