package com.iivresse.chat.messenger;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientConfigurationBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.LettuceClientOptionsBuilderCustomizer;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Component
@ConditionalOnProperty(name = "messenger.redis.enabled", havingValue = "true")
final class RedisNotifications {
    private static final Logger LOG = LoggerFactory.getLogger(RedisNotifications.class);
    private static final ChannelTopic TOPIC = new ChannelTopic("messenger:messages-changed:v1");
    private static final Pattern INSTANCE_ID = Pattern.compile("[0-9a-f]{32}");
    private static final int MAX_HINT_BYTES = 32 + 1 + 256 + 1 + 256;
    static final int PUBLISH_QUEUE_CAPACITY = 256;

    private final String instanceId = UUID.randomUUID().toString().replace("-", "");
    private final ScheduledExecutorService startup = Executors.newSingleThreadScheduledExecutor(
            task -> new Thread(task, "messenger-redis-startup"));
    // A full queue drops remote hints. Receivers can recover from the database by cursor.
    private final ThreadPoolExecutor publisher = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(PUBLISH_QUEUE_CAPACITY),
            task -> new Thread(task, "messenger-redis-publish"), new ThreadPoolExecutor.DiscardPolicy());
    private final RedisMessageListenerContainer subscriber = new RedisMessageListenerContainer();
    private final StringRedisTemplate redis;
    private final MessengerSocket socket;

    RedisNotifications(RedisConnectionFactory factory, StringRedisTemplate redis, MessengerSocket socket) {
        this.redis = redis;
        this.socket = socket;
        subscriber.setConnectionFactory(factory);
        // Receiving a hint only flags local sockets. Website revalidation runs in MessengerSocket.flush.
        subscriber.setTaskExecutor(Runnable::run);
        subscriber.setSubscriptionExecutor(new SimpleAsyncTaskExecutor("messenger-redis-subscribe-"));
        subscriber.addMessageListener(this::receive, TOPIC);
        subscriber.afterPropertiesSet();
    }

    @EventListener(ApplicationReadyEvent.class)
    synchronized void start() {
        if (!startup.isShutdown()) {
            startup.scheduleWithFixedDelay(this::ensureSubscriptionStarted, 0, 1, TimeUnit.SECONDS);
        }
    }

    private synchronized void ensureSubscriptionStarted() {
        if (startup.isShutdown() || subscriber.isRunning()) {
            return;
        }
        try {
            subscriber.start();
        } catch (RuntimeException failure) {
            // A failed initial start still marks the container running.
            subscriber.stop();
            LOG.debug("Messenger Redis subscription startup failure", failure);
            LOG.warn("Messenger Redis subscription startup failed. Retrying in one second.");
        }
    }

    @PreDestroy
    @EventListener(ContextClosedEvent.class)
    synchronized void close() {
        if (startup.isShutdown()) {
            return;
        }
        // ContextClosedEvent runs before Lettuce's lifecycle stop. Share the startup lock
        // so an in-flight subscription attempt completes before destroying the listener.
        startup.shutdown();
        publisher.shutdownNow();
        try {
            subscriber.destroy();
        } catch (Exception failure) {
            LOG.warn("Messenger Redis subscription shutdown failed.", failure);
        }
    }

    void publish(String senderId, String recipientId) {
        publisher.execute(() -> publishHint(senderId, recipientId));
    }

    private void publishHint(String senderId, String recipientId) {
        try {
            redis.convertAndSend(TOPIC.getTopic(), instanceId + ":" + senderId + ":" + recipientId);
        } catch (RuntimeException failure) {
            LOG.debug("Messenger Redis publish failure", failure);
            LOG.warn("Messenger Redis publish failed for a committed message.");
        }
    }

    private void receive(Message message, byte[] pattern) {
        byte[] payload = message.getBody();
        if (payload.length > MAX_HINT_BYTES) {
            return;
        }
        String[] fields = new String(payload, StandardCharsets.US_ASCII).split(":", -1);
        if (fields.length != 3 || !INSTANCE_ID.matcher(fields[0]).matches() || instanceId.equals(fields[0])
                || !WebsiteAccounts.isValidUserId(fields[1]) || !WebsiteAccounts.isValidUserId(fields[2])
                || fields[1].equals(fields[2])) {
            return;
        }
        socket.messagesChanged(fields[1], fields[2]);
    }
}

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "messenger.redis.enabled", havingValue = "true")
@Import(RedisAutoConfiguration.class)
class MessengerRedisConfiguration {
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(1);

    @Bean
    LettuceClientConfigurationBuilderCustomizer messengerRedisCommandTimeout(RedisProperties properties) {
        return builder -> {
            if (properties.getTimeout() == null) {
                builder.commandTimeout(DEFAULT_TIMEOUT);
            }
        };
    }

    @Bean
    LettuceClientOptionsBuilderCustomizer messengerRedisClientOptions(RedisProperties properties) {
        return builder -> {
            builder.disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS);
            if (properties.getConnectTimeout() == null) {
                builder.socketOptions(SocketOptions.builder().connectTimeout(DEFAULT_TIMEOUT).build());
            }
        };
    }
}
