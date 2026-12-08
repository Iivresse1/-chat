package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/messenger/profile")
final class ProfileController {
    private final JdbcClient jdbc;

    ProfileController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    Profile profile(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession session) {
        return jdbc.sql("""
                SELECT nickname, signature, avatar IS NOT NULL AS has_avatar
                FROM messenger_profiles WHERE user_id = :userId
                """)
                .param("userId", session.userId())
                .query((row, rowNumber) -> new Profile(session.userId(), session.username(),
                        row.getString("nickname") == null ? session.username() : row.getString("nickname"),
                        row.getString("signature"), row.getBoolean("has_avatar") ? "/api/messenger/profile/avatar" : null))
                .optional()
                .orElseGet(() -> new Profile(session.userId(), session.username(), session.username(), "", null));
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Profile(String userId, String username, String nickname, String signature, String avatarUrl) {}
}
