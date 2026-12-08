package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RealtimeHttpTest {
    private static final String CONVERSATIONS = "/api/messenger/conversations";
    private static final String REQUESTS = "/api/messenger/friend-requests";
    private static final String CHANGED = "{\"type\":\"messages_changed\"}";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> ACCOUNTS = ConcurrentHashMap.newKeySet();
    private static final Set<String> REVOKED = ConcurrentHashMap.newKeySet();
    private static final HttpServer WEBSITE = startWebsite();
    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void websiteUrl(DynamicPropertyRegistry properties) {
        properties.add("messenger.website-url", () -> "http://127.0.0.1:" + WEBSITE.getAddress().getPort());
    }

    @AfterAll
    static void stopWebsite() {
        WEBSITE.stop(0);
    }

    @Test
    void upgradeRequiresMatchingOriginAndCurrentWebsiteIdentity() throws Exception {
        String alice = account();
        assertRejected(null, alice, origin(), 401);
        assertRejected(alice, account(), origin(), 409);
        assertRejected(alice, alice, "http://localhost:" + port, 403);
        assertRejected(alice, alice, null, 403);
        try (var socket = connect(alice)) {
            assertThat(socket.frames.poll(5, TimeUnit.SECONDS)).isEqualTo(CHANGED);
        }
        try (var throughProxy = new SocketProbe()) {
            throughProxy.socket = upgrade(alice, "https://127.0.0.1")
                    .header("X-Forwarded-For", "192.0.2.42")
                    .header("X-Forwarded-Proto", "https")
                    .buildAsync(socketUrl(alice), throughProxy).get(5, TimeUnit.SECONDS);
            assertThat(throughProxy.frames.poll(5, TimeUnit.SECONDS)).isEqualTo(CHANGED);
        }
    }

    @Test
    void participantsRecoverPersistedMessagesAndRevokedSocketReceivesNothing() throws Exception {
        String alice = account();
        String bob = account();
        String carol = account();
        String requestId = ok(send("POST", REQUESTS, alice, Map.of("user_id", bob))).path("id").asText();
        ok(send("POST", REQUESTS + "/" + requestId + "/accept", bob, null));
        String conversationId = ok(send("POST", CONVERSATIONS, alice, Map.of("user_id", bob))).path("id").asText();
        String messages = CONVERSATIONS + "/" + conversationId + "/messages";

        try (var sender = connect(alice); var recipient = connect(bob); var outsider = connect(carol)) {
            for (var socket : new SocketProbe[]{sender, recipient, outsider}) {
                assertThat(socket.frames.poll(5, TimeUnit.SECONDS)).isEqualTo(CHANGED);
            }
            var firstInput = Map.of("client_message_id", UUID.randomUUID().toString(), "text", "first");
            var first = ok(send("POST", messages, alice, firstInput));
            assertThat(recipient.frames.poll(5, TimeUnit.SECONDS)).isEqualTo(CHANGED);
            assertThat(sender.frames.poll(5, TimeUnit.SECONDS)).isEqualTo(CHANGED);
            var history = ok(send("GET", messages + "?after=0", bob, null)).path("messages");
            assertThat(history).hasSize(1);
            assertThat(history.get(0).path("id")).isEqualTo(first.path("id"));
            assertThat(send("GET", messages + "?after=0", carol, null).statusCode()).isEqualTo(404);
            assertThat(ok(send("POST", messages, alice, firstInput)).path("id")).isEqualTo(first.path("id"));
            assertThat(recipient.frames.poll(600, TimeUnit.MILLISECONDS)).isNull();
            recipient.close();

            var second = ok(send("POST", messages, alice, Map.of(
                    "client_message_id", UUID.randomUUID().toString(), "text", "missed while offline")));
            try (var reconnected = connect(bob)) {
                assertThat(reconnected.frames.poll(5, TimeUnit.SECONDS)).isEqualTo(CHANGED);
                var recovery = ok(send("GET", messages + "?after=" + first.path("cursor").asLong(), bob, null));
                assertThat(recovery.path("messages")).hasSize(1);
                assertThat(recovery.path("messages").get(0).path("id")).isEqualTo(second.path("id"));
                String read = CONVERSATIONS + "/" + conversationId + "/read";
                long latest = second.path("cursor").asLong();
                ok(send("PUT", read, bob, Map.of("cursor", latest)));
                assertThat(ok(send("PUT", read, bob, Map.of("cursor", first.path("cursor").asLong())))
                        .path("read_cursor").asLong()).isEqualTo(latest);
                REVOKED.add(bob);
                ok(send("POST", messages, alice, Map.of(
                        "client_message_id", UUID.randomUUID().toString(), "text", "after logout")));
                assertThat(reconnected.frames.poll(5, TimeUnit.SECONDS)).isEqualTo("close:1008");
                assertThat(send("GET", messages, bob, null).statusCode()).isEqualTo(401);
            }
            assertThat(outsider.frames.poll()).isNull();
        }
    }

    private void assertRejected(String cookie, String expected, String origin, int status) {
        var error = assertThrows(ExecutionException.class, () ->
                upgrade(cookie, origin).buildAsync(socketUrl(expected), new SocketProbe())
                        .get(5, TimeUnit.SECONDS));
        assertThat(error.getCause()).isInstanceOfSatisfying(WebSocketHandshakeException.class, failure ->
                assertThat(failure.getResponse().statusCode()).isEqualTo(status));
    }

    private SocketProbe connect(String user) throws Exception {
        var listener = new SocketProbe();
        listener.socket = upgrade(user, origin()).buildAsync(socketUrl(user), listener).get(5, TimeUnit.SECONDS);
        return listener;
    }

    private WebSocket.Builder upgrade(String cookie, String origin) {
        var builder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5));
        if (cookie != null) builder.header("Cookie", "introduceai_session=" + cookie);
        if (origin != null) builder.header("Origin", origin);
        return builder;
    }

    private URI socketUrl(String expected) {
        return URI.create("ws://127.0.0.1:" + port + "/ws/messenger?user_id=" + expected);
    }

    private String origin() {
        return "http://127.0.0.1:" + port;
    }

    private HttpResponse<String> send(String method, String path, String actor, Object data) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(origin() + path))
                .timeout(Duration.ofSeconds(5))
                .header("Cookie", "introduceai_session=" + actor)
                .header("X-Messenger-User-Id", actor);
        var body = HttpRequest.BodyPublishers.noBody();
        if (data != null) {
            request.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(data));
        }
        return http.send(request.method(method, body).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode ok(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static String account() {
        String id = UUID.randomUUID().toString();
        ACCOUNTS.add(id);
        return id;
    }

    private static HttpServer startWebsite() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/auth/session", exchange -> {
                String cookie = exchange.getRequestHeaders().getFirst("Cookie");
                String id = cookie == null ? "" : cookie.replaceFirst("^introduceai_session=", "");
                boolean authenticated = ACCOUNTS.contains(id) && !REVOKED.contains(id);
                respond(exchange, 200, authenticated ? Map.of(
                        "authenticated", true, "user_id", id, "username", id, "expires_at", 4_102_444_800L)
                        : Map.of("authenticated", false));
            });
            server.createContext("/api/auth/users/", exchange -> {
                String id = exchange.getRequestURI().getPath().substring("/api/auth/users/".length());
                respond(exchange, ACCOUNTS.contains(id) ? 200 : 404, Map.of("user_id", id, "username", id));
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void respond(HttpExchange exchange, int status, Map<String, ?> data) throws IOException {
        byte[] body = JSON.writeValueAsBytes(data);
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private static class SocketProbe implements WebSocket.Listener, AutoCloseable {
        private final BlockingQueue<String> frames = new LinkedBlockingQueue<>();
        private final StringBuilder text = new StringBuilder();
        private WebSocket socket;

        @Override
        public CompletionStage<?> onText(WebSocket source, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                frames.add(text.toString());
                text.setLength(0);
            }
            source.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket source, int status, String reason) {
            frames.add("close:" + status);
            return null;
        }

        @Override
        public void close() {
            if (socket != null) socket.abort();
        }
    }
}
