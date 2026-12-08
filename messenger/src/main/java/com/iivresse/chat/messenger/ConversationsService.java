package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

@Service
class ConversationsService {
    private static final String SUMMARIES = """
            SELECT c.id, peer.user_id AS peer_id, peer.username AS peer_username,
                   coalesce(p.nickname, peer.username) AS peer_nickname, f.user_low IS NOT NULL AS can_send,
                   last.id AS message_id, last.cursor, last.sender_id, last.text, last.created_at,
                   (SELECT count(*) FROM messenger_messages m
                    WHERE m.conversation_id = c.id AND m.sender_id = peer.user_id
                      AND m.cursor > CASE WHEN c.user_low = :actor THEN c.read_low ELSE c.read_high END) AS unread_count
            FROM messenger_conversations c
            LEFT JOIN messenger_friendships f USING (user_low, user_high)
            CROSS JOIN LATERAL (
                SELECT CASE WHEN c.user_low = :actor THEN c.user_high ELSE c.user_low END,
                       CASE WHEN c.user_low = :actor THEN coalesce(f.username_high, c.username_high)
                            ELSE coalesce(f.username_low, c.username_low) END
            ) peer(user_id, username)
            LEFT JOIN messenger_profiles p ON p.user_id = peer.user_id
            LEFT JOIN messenger_messages last ON last.conversation_id = c.id AND last.cursor = c.last_cursor
            WHERE :actor IN (c.user_low, c.user_high)
            """;
    private static final RowMapper<Summary> SUMMARY = (row, index) -> {
        UUID messageId = row.getObject("message_id", UUID.class);
        Message lastMessage = messageId == null ? null : new Message(messageId, row.getLong("cursor"),
                row.getString("sender_id"), row.getString("text"),
                row.getObject("created_at", OffsetDateTime.class).toInstant());
        return new Summary(row.getObject("id", UUID.class), row.getString("peer_id"), row.getString("peer_username"),
                row.getString("peer_nickname"), row.getBoolean("can_send"), lastMessage, row.getLong("unread_count"));
    };

    private static final RowMapper<Message> MESSAGE = (row, index) ->
            new Message(row.getObject("id", UUID.class), row.getLong("cursor"), row.getString("sender_id"),
                    row.getString("text"), row.getObject("created_at", OffsetDateTime.class).toInstant());

    private final JdbcClient jdbc;
    private final FriendPairLock pairLock;

    private final ApplicationEventPublisher events;

    ConversationsService(JdbcClient jdbc, FriendPairLock pairLock, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.pairLock = pairLock;
        this.events = events;
    }

    @Transactional
    public Summary open(String actor, String peer) {
        var pair = pairLock.acquire(actor, peer);
        UUID id = jdbc.sql("""
                INSERT INTO messenger_conversations (id, user_low, user_high, username_low, username_high)
                SELECT :id, user_low, user_high, username_low, username_high
                FROM messenger_friendships WHERE user_low = :low AND user_high = :high
                ON CONFLICT (user_low, user_high) DO UPDATE SET
                    username_low = excluded.username_low, username_high = excluded.username_high
                RETURNING id
                """)
                .param("id", UUID.randomUUID()).param("low", pair.low()).param("high", pair.high())
                .query(UUID.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
        return jdbc.sql(SUMMARIES + " AND c.id = :id")
                .param("actor", actor).param("id", id).query(SUMMARY).single();
    }

    @Transactional
    public Message send(String actor, UUID id, UUID clientId, String text) {
        var participants = participants(actor, id);
        var pair = pairLock.acquire(participants.low(), participants.high());

        var prior = jdbc.sql("""
                SELECT * FROM messenger_messages
                WHERE conversation_id = :id AND sender_id = :actor AND client_message_id = :clientId
                """)
                .param("id", id).param("actor", actor).param("clientId", clientId).query(MESSAGE).optional();
        if (prior.isPresent()) {
            if (!prior.get().text().equals(text)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            }
            return prior.get();
        }
        if (!jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM messenger_friendships WHERE user_low = :low AND user_high = :high)
                """).param("low", pair.low()).param("high", pair.high()).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        long cursor = jdbc.sql("""
                UPDATE messenger_conversations SET last_cursor = last_cursor + 1
                WHERE id = :id RETURNING last_cursor
                """).param("id", id).query(Long.class).single();
        var message = jdbc.sql("""
                INSERT INTO messenger_messages (conversation_id, cursor, id, sender_id, client_message_id, text)
                VALUES (:id, :cursor, :messageId, :actor, :clientId, :text)
                RETURNING *
                """)
                .param("id", id).param("cursor", cursor).param("messageId", UUID.randomUUID())
                .param("actor", actor).param("clientId", clientId).param("text", text).query(MESSAGE).single();
        events.publishEvent(new MessageCommitted(id, message.id(), cursor, actor, participants.peerOf(actor)));
        return message;
    }

    History history(String actor, UUID id, Long before, Long after, int limit) {
        participants(actor, id);
        String bounds;
        if (after != null) {
            bounds = " AND cursor > :bound ORDER BY cursor ASC LIMIT :limit";
        } else {
            bounds = " AND cursor < :bound ORDER BY cursor DESC LIMIT :limit";
        }
        var page = jdbc.sql("SELECT * FROM messenger_messages WHERE conversation_id = :id" + bounds)
                .param("id", id).param("bound", after != null ? after : before == null ? Long.MAX_VALUE : before)
                .param("limit", limit + 1).query(MESSAGE).list();
        boolean hasMore = page.size() > limit;
        var messages = new ArrayList<>(page.subList(0, Math.min(limit, page.size())));
        if (after == null) Collections.reverse(messages);
        return new History(messages, hasMore);
    }

    @Transactional
    public ReadPosition markRead(String actor, UUID id, long cursor) {
        var members = participants(actor, id);
        String column = actor.equals(members.low()) ? "read_low" : "read_high";
        return jdbc.sql("""
                UPDATE messenger_conversations SET %s = greatest(%s, :cursor)
                WHERE id = :id AND last_cursor >= :cursor
                RETURNING %s
                """.formatted(column, column, column))
                .param("id", id).param("cursor", cursor).query(Long.class).optional()
                .map(ReadPosition::new).orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST));
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record ReadPosition(long readCursor) {}

    Participants participants(String actor, UUID id) {
        return jdbc.sql("""
                SELECT user_low, user_high FROM messenger_conversations
                WHERE id = :id AND :actor IN (user_low, user_high)
                """).param("id", id).param("actor", actor)
                .query((row, index) -> new Participants(row.getString("user_low"), row.getString("user_high")))
                .optional().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    record Participants(String low, String high) {
        String peerOf(String actor) {
            return actor.equals(low) ? high : low;
        }
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Message(UUID id, long cursor, String senderId, String text, Instant createdAt) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record History(List<Message> messages, boolean hasMore) {}

    List<Summary> list(String actor) {
        return jdbc.sql(SUMMARIES + " ORDER BY coalesce(last.created_at, c.created_at) DESC, c.id")
                .param("actor", actor).query(SUMMARY).list();
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Summary(UUID id, String peerId, String peerUsername, String peerNickname, boolean canSend,
                   Message lastMessage, long unreadCount) {}
}
