package com.iivresse.chat.messenger;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PingMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
final class MessengerSocket extends TextWebSocketHandler {
    private static final long RECHECK_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final TextMessage CHANGED = new TextMessage("{\"type\":\"messages_changed\"}");
    private final ConcurrentHashMap<String, Connection> connections = new ConcurrentHashMap<>();
    private final WebsiteAccounts website;

    MessengerSocket(WebsiteAccounts website) {
        this.website = website;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession socket) {
        var session = (WebsiteSession) socket.getAttributes().remove(WebsiteSession.REQUEST_ATTRIBUTE);
        var cookie = (String) socket.getAttributes().remove(WebsiteSessionFilter.COOKIE_ATTRIBUTE);
        socket.setTextMessageSizeLimit(1024);
        connections.put(socket.getId(), new Connection(socket, session.userId(), cookie));
    }

    @TransactionalEventListener
    void messagesChanged(MessageCommitted event) {
        connections.values().forEach(connection -> {
            if (connection.userId.equals(event.senderId()) || connection.userId.equals(event.recipientId())) {
                connection.changed.set(true);
            }
        });
    }

    @Scheduled(fixedDelay = 250)
    void flush() {
        for (var connection : connections.values()) {
            if (!connection.socket.isOpen()) {
                connections.remove(connection.socket.getId(), connection);
                continue;
            }
            boolean changed = connection.changed.getAndSet(false);
            if (changed || System.nanoTime() - connection.lastCheck >= RECHECK_NANOS) {
                refresh(connection, changed);
            }
        }
    }

    private void refresh(Connection connection, boolean changed) {
        try {
            var session = website.session(connection.cookie);
            if (session == null || !connection.userId.equals(session.userId())) {
                disconnect(connection.socket, CloseStatus.POLICY_VIOLATION);
                return;
            }
            connection.lastCheck = System.nanoTime();
            connection.socket.sendMessage(changed ? CHANGED : new PingMessage());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            disconnect(connection.socket, CloseStatus.SERVER_ERROR);
        } catch (IOException | IllegalStateException exception) {
            disconnect(connection.socket, CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession socket, TextMessage message) {
        disconnect(socket, CloseStatus.NOT_ACCEPTABLE);
    }

    @Override
    public void handleTransportError(WebSocketSession socket, Throwable exception) {
        disconnect(socket, CloseStatus.SERVER_ERROR);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession socket, CloseStatus status) {
        connections.remove(socket.getId());
    }

    private void disconnect(WebSocketSession socket, CloseStatus status) {
        connections.remove(socket.getId());
        try {
            socket.close(status);
        } catch (IOException ignored) {
            // The transport is already unusable.
        }
    }

    private static final class Connection {
        private final WebSocketSession socket;
        private final String userId;
        private final String cookie;
        // The initial notification is sent after registration so clients can safely catch up.
        private final AtomicBoolean changed = new AtomicBoolean(true);
        private long lastCheck = System.nanoTime();

        private Connection(WebSocketSession socket, String userId, String cookie) {
            this.socket = socket;
            this.userId = userId;
            this.cookie = cookie;
        }
    }
}
