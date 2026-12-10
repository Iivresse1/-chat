package com.iivresse.chat.messenger;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
final class RealtimeNotifications {
    private final MessengerSocket socket;
    private final ObjectProvider<RedisNotifications> redis;

    RealtimeNotifications(MessengerSocket socket, ObjectProvider<RedisNotifications> redis) {
        this.socket = socket;
        this.redis = redis;
    }

    @TransactionalEventListener
    void messageCommitted(MessageCommitted event) {
        socket.messagesChanged(event.senderId(), event.recipientId());
        redis.ifAvailable(broker -> broker.publish(event.senderId(), event.recipientId()));
    }
}
