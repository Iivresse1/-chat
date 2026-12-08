package com.iivresse.chat.messenger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Use this lock before reading or changing state that governs interactions between two users. */
@Component
class FriendPairLock {
    private final JdbcClient jdbc;

    FriendPairLock(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Pair acquire(String first, String second) {
        if (first.equals(second)) {
            throw new IllegalArgumentException("A friend pair requires two distinct users");
        }
        Pair pair = first.compareTo(second) < 0 ? new Pair(first, second) : new Pair(second, first);
        String key = "messenger.friend-pair:" + pair.low().length() + ":" + pair.low() + pair.high();
        jdbc.sql("select pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", key)
                .query((row, rowNum) -> Boolean.TRUE).single();
        return pair;
    }

    record Pair(String low, String high) {}
}
