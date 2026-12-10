package com.iivresse.chat.messenger;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedisNotificationsTest {
    @Test
    void blockedRedisDoesNotHoldUpLocalHintsAndOverflowIsDropped() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var socket = mock(MessengerSocket.class);
        var broker = new RedisNotifications(mock(RedisConnectionFactory.class), redis, socket);
        var beans = new StaticListableBeanFactory(Map.of("redisNotifications", broker));
        var localNotifications = new RealtimeNotifications(socket, beans.getBeanProvider(RedisNotifications.class));
        var conversation = UUID.randomUUID();
        var firstPublish = new CountDownLatch(1);
        var releasePublish = new CountDownLatch(1);
        var lastQueuedPublish = new CountDownLatch(1);
        var markerPublish = new CountDownLatch(1);
        when(redis.convertAndSend(anyString(), anyString())).thenAnswer(call -> {
            String payload = call.getArgument(1);
            if (payload.endsWith(":first:bob")) {
                firstPublish.countDown();
                releasePublish.await(10, TimeUnit.SECONDS);
            } else if (payload.endsWith(":last:bob")) {
                lastQueuedPublish.countDown();
            } else if (payload.endsWith(":marker:bob")) {
                markerPublish.countDown();
            }
            return 1L;
        });

        var caller = Executors.newSingleThreadExecutor();
        try {
            caller.submit(() -> localNotifications.messageCommitted(
                            new MessageCommitted(conversation, UUID.randomUUID(), 1, "first", "bob")))
                    .get(5, TimeUnit.SECONDS);
            assertThat(firstPublish.await(5, TimeUnit.SECONDS)).isTrue();
            caller.submit(() -> {
                for (int i = 1; i < RedisNotifications.PUBLISH_QUEUE_CAPACITY; i++) {
                    broker.publish("queued", "bob");
                }
                broker.publish("last", "bob");
                localNotifications.messageCommitted(
                        new MessageCommitted(conversation, UUID.randomUUID(), 2, "overflow", "bob"));
            }).get(5, TimeUnit.SECONDS);
            verify(socket).messagesChanged("first", "bob");
            verify(socket).messagesChanged("overflow", "bob");

            releasePublish.countDown();
            assertThat(lastQueuedPublish.await(5, TimeUnit.SECONDS)).isTrue();
            broker.publish("marker", "bob");
            assertThat(markerPublish.await(5, TimeUnit.SECONDS)).isTrue();
            verify(redis, never()).convertAndSend(anyString(), endsWith(":overflow:bob"));
        } finally {
            releasePublish.countDown();
            caller.shutdownNow();
            broker.close();
        }
    }
}
