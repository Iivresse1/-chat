package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

@Service
class FriendsService {
    private static final RowMapper<Application> APPLICATION = (row, index) -> new Application(
            row.getObject("id", UUID.class), row.getString("sender_id"), row.getString("sender_username"),
            row.getString("recipient_id"), row.getString("recipient_username"), row.getString("status"));

    private final JdbcClient jdbc;
    private final FriendPairLock locks;
    private final BlocksService blocks;

    FriendsService(JdbcClient jdbc, FriendPairLock locks, BlocksService blocks) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.blocks = blocks;
    }

    @Transactional
    public Application send(WebsiteSession actor, String target, String targetUsername) {
        var pair = locks.acquire(actor.userId(), target);
        if (blocks.existsForPair(pair) || friendshipExists(pair)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }
        var pending = jdbc.sql("""
                SELECT * FROM messenger_friend_requests
                WHERE user_low = :low AND user_high = :high AND status = 'pending'
                """)
                .param("low", pair.low()).param("high", pair.high())
                .query(APPLICATION).optional();
        if (pending.isPresent()) {
            return pending.get();
        }
        return jdbc.sql("""
                INSERT INTO messenger_friend_requests (id, sender_id, sender_username, recipient_id, recipient_username)
                VALUES (:id, :sender, :senderUsername, :recipient, :recipientUsername)
                RETURNING *
                """)
                .param("id", UUID.randomUUID()).param("sender", actor.userId()).param("senderUsername", actor.username())
                .param("recipient", target).param("recipientUsername", targetUsername)
                .query(APPLICATION).single();
    }

    Applications applications(String userId) {
        var pending = jdbc.sql("""
                SELECT * FROM messenger_friend_requests
                WHERE status = 'pending' AND (sender_id = :userId OR recipient_id = :userId)
                ORDER BY created_at DESC, id
                """)
                .param("userId", userId).query(APPLICATION).list();
        return new Applications(
                pending.stream().filter(application -> userId.equals(application.recipientId())).toList(),
                pending.stream().filter(application -> userId.equals(application.senderId())).toList());
    }

    @Transactional
    public Application decide(String recipient, UUID id, Decision decision) {
        String sender = jdbc.sql("""
                SELECT sender_id FROM messenger_friend_requests WHERE id = :id AND recipient_id = :recipient
                """)
                .param("id", id).param("recipient", recipient).query(String.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        var pair = locks.acquire(sender, recipient);
        var application = applicationForRecipient(id, recipient);
        if (decision.status.equals(application.status())) {
            return application;
        }
        if (!"pending".equals(application.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        }

        if (decision == Decision.ACCEPT) {
            createFriendship(pair, application);
        }
        return jdbc.sql("""
                UPDATE messenger_friend_requests SET status = :status WHERE id = :id RETURNING *
                """)
                .param("id", id).param("status", decision.status).query(APPLICATION).single();
    }

    boolean friendshipExists(FriendPairLock.Pair pair) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM messenger_friendships WHERE user_low = :low AND user_high = :high)
                """)
                .param("low", pair.low()).param("high", pair.high())
                .query(Boolean.class).single();
    }

    private void createFriendship(FriendPairLock.Pair pair, Application application) {
        boolean senderIsLow = pair.low().equals(application.senderId());
        jdbc.sql("""
                INSERT INTO messenger_friendships (user_low, user_high, username_low, username_high)
                VALUES (:low, :high, :lowName, :highName)
                """)
                .param("low", pair.low()).param("high", pair.high())
                .param("lowName", senderIsLow ? application.senderUsername() : application.recipientUsername())
                .param("highName", senderIsLow ? application.recipientUsername() : application.senderUsername())
                .update();
    }

    private Application applicationForRecipient(UUID id, String recipient) {
        return jdbc.sql("""
                SELECT * FROM messenger_friend_requests WHERE id = :id AND recipient_id = :recipient
                """)
                .param("id", id).param("recipient", recipient)
                .query(APPLICATION).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    List<Contact> contacts(String userId) {
        return jdbc.sql("""
                SELECT peer.user_id, peer.username, coalesce(profile.nickname, peer.username) AS nickname
                FROM (
                    SELECT user_high AS user_id, username_high AS username FROM messenger_friendships
                    WHERE user_low = :userId
                    UNION ALL
                    SELECT user_low, username_low FROM messenger_friendships WHERE user_high = :userId
                ) peer
                LEFT JOIN messenger_profiles profile ON profile.user_id = peer.user_id
                ORDER BY lower(coalesce(profile.nickname, peer.username)), peer.user_id
                """)
                .param("userId", userId)
                .query((row, index) -> new Contact(row.getString("user_id"), row.getString("username"),
                        row.getString("nickname"))).list();
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Contact(String userId, String username, String nickname) {}

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record Application(UUID id, String senderId, String senderUsername,
                       String recipientId, String recipientUsername, String status) {}

    enum Decision {
        ACCEPT("accepted"),
        REJECT("rejected");

        private final String status;

        Decision(String status) {
            this.status = status;
        }
    }

    record Applications(List<Application> incoming, List<Application> outgoing) {}
}
