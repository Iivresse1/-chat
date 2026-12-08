package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.Objects;

@RestController
@RequestMapping("/api/messenger/profile")
final class ProfileController {
    private static final String AVATAR_URL = "/api/messenger/profile/avatar";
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
                        Objects.requireNonNullElse(row.getString("nickname"), session.username()),
                        row.getString("signature"), row.getBoolean("has_avatar") ? AVATAR_URL : null))
                .optional()
                .orElseGet(() -> new Profile(session.userId(), session.username(), session.username(), "", null));
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    Profile update(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession session,
                   @RequestBody ProfileEdit edit) {
        String nickname = profileText(edit.nickname(), 64);
        String signature = profileText(edit.signature(), 160);
        if (nickname.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        jdbc.sql("""
                INSERT INTO messenger_profiles (user_id, nickname, signature)
                VALUES (:userId, :nickname, :signature)
                ON CONFLICT (user_id) DO UPDATE SET nickname = EXCLUDED.nickname, signature = EXCLUDED.signature
                """).param("userId", session.userId()).param("nickname", nickname).param("signature", signature).update();
        return profile(session);
    }

    @GetMapping(value = "/avatar", produces = MediaType.IMAGE_PNG_VALUE)
    byte[] avatar(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession session) {
        return jdbc.sql("SELECT avatar FROM messenger_profiles WHERE user_id = :userId AND avatar IS NOT NULL")
                .param("userId", session.userId()).query((row, rowNumber) -> row.getBytes("avatar")).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @PutMapping(value = "/avatar", consumes = {MediaType.IMAGE_PNG_VALUE, MediaType.IMAGE_JPEG_VALUE})
    Profile updateAvatar(@RequestAttribute(WebsiteSession.REQUEST_ATTRIBUTE) WebsiteSession session,
                         HttpServletRequest request) throws IOException {
        byte[] avatar = AvatarImage.read(request);
        jdbc.sql("""
                INSERT INTO messenger_profiles (user_id, avatar) VALUES (:userId, :avatar)
                ON CONFLICT (user_id) DO UPDATE SET avatar = EXCLUDED.avatar
                """).param("userId", session.userId()).param("avatar", avatar).update();
        return profile(session);
    }

    private static String profileText(String input, int maxLength) {
        if (input == null || input.codePoints().anyMatch(codePoint ->
                Character.isISOControl(codePoint) || (codePoint >= 0xD800 && codePoint <= 0xDFFF))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String text = input.strip();
        if (text.codePointCount(0, text.length()) > maxLength) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        return text;
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Profile(String userId, String username, String nickname, String signature, String avatarUrl) {}

    record ProfileEdit(String nickname, String signature) {}
}
