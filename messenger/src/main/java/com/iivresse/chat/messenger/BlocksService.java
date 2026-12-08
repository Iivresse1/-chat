package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
class BlocksService {
    private final JdbcClient jdbc;
    private final FriendPairLock locks;

    BlocksService(JdbcClient jdbc, FriendPairLock locks) {
        this.jdbc = jdbc;
        this.locks = locks;
    }

    @Transactional
    public void deleteFriend(String actor, String target) {
        deleteFriendship(locks.acquire(actor, target));
    }

    @Transactional
    public void block(String actor, String target, String targetUsername) {
        var pair = locks.acquire(actor, target);
        jdbc.sql("""
                INSERT INTO messenger_blocks (blocker_id, blocked_id, blocked_username)
                VALUES (:actor, :target, :username)
                ON CONFLICT (blocker_id, blocked_id) DO NOTHING
                """)
                .param("actor", actor).param("target", target).param("username", targetUsername)
                .update();
        deleteFriendship(pair);
        jdbc.sql("""
                UPDATE messenger_friend_requests SET status = 'cancelled'
                WHERE user_low = :low AND user_high = :high AND status = 'pending'
                """)
                .param("low", pair.low()).param("high", pair.high())
                .update();
    }

    @Transactional
    public void unblock(String actor, String target) {
        locks.acquire(actor, target);
        jdbc.sql("DELETE FROM messenger_blocks WHERE blocker_id = :actor AND blocked_id = :target")
                .param("actor", actor).param("target", target)
                .update();
    }

    List<BlockedContact> list(String actor) {
        return jdbc.sql("""
                SELECT blocked_id, blocked_username FROM messenger_blocks
                WHERE blocker_id = :actor ORDER BY created_at DESC, blocked_id
                """)
                .param("actor", actor)
                .query((row, index) -> new BlockedContact(row.getString("blocked_id"),
                        row.getString("blocked_username"))).list();
    }

    boolean existsForPair(FriendPairLock.Pair pair) {
        return jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM messenger_blocks
                WHERE (blocker_id, blocked_id) IN ((:low, :high), (:high, :low)))
                """)
                .param("low", pair.low()).param("high", pair.high())
                .query(Boolean.class).single();
    }

    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    record BlockedContact(String userId, String username) {}

    private void deleteFriendship(FriendPairLock.Pair pair) {
        jdbc.sql("DELETE FROM messenger_friendships WHERE user_low = :low AND user_high = :high")
                .param("low", pair.low()).param("high", pair.high())
                .update();
    }
}
