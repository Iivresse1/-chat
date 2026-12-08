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
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConversationsHttpTest {
    private static final String CONVERSATIONS = "/api/messenger/conversations";
    private static final String REQUESTS = "/api/messenger/friend-requests";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> ACCOUNTS = new ConcurrentHashMap<>();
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
    void simultaneousContactOpensShareOnePrivateConversation() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");

        assertThat(send("POST", CONVERSATIONS, alice, Map.of("user_id", bob)).statusCode()).isEqualTo(403);
        befriend(alice, bob);

        var fromAlice = http.sendAsync(request("POST", CONVERSATIONS, alice, Map.of("user_id", bob)),
                HttpResponse.BodyHandlers.ofString());
        var fromBob = http.sendAsync(request("POST", CONVERSATIONS, bob, Map.of("user_id", alice)),
                HttpResponse.BodyHandlers.ofString());
        var conversation = ok(fromAlice.join());
        assertThat(conversation.path("id").asText()).isNotBlank();
        assertThat(conversation.path("peer_id").asText()).isEqualTo(bob);
        assertThat(ok(fromBob.join()).path("id")).isEqualTo(conversation.path("id"));
        assertThat(get(CONVERSATIONS, alice)).hasSize(1);
        assertThat(get(CONVERSATIONS, bob)).hasSize(1);
        assertThat(get(CONVERSATIONS, carol)).isEmpty();
    }

    @Test
    void retryPersistsOneMessageAndHistoryPagesOnlyForParticipants() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");
        befriend(alice, bob);
        String path = conversationPath(alice, bob) + "/messages";

        var draft = Map.of("client_message_id", UUID.randomUUID().toString(), "text", "第一条消息");
        var first = http.sendAsync(request("POST", path, alice, draft), HttpResponse.BodyHandlers.ofString());
        var retry = http.sendAsync(request("POST", path, alice, draft), HttpResponse.BodyHandlers.ofString());
        var original = ok(first.join());
        assertThat(original.path("id").asText()).isNotBlank();
        assertThat(original.path("cursor").asLong()).isEqualTo(1);
        assertThat(original.path("sender_id").asText()).isEqualTo(alice);
        assertThat(ok(retry.join())).isEqualTo(original);
        assertThat(send("POST", path, alice, Map.of("client_message_id", draft.get("client_message_id"),
                "text", "different")).statusCode()).isEqualTo(409);
        var reply = ok(send("POST", path, bob, Map.of("client_message_id", draft.get("client_message_id"),
                "text", "reply")));
        assertThat(reply.path("cursor").asLong()).isEqualTo(2);

        var latest = get(path + "?limit=1", bob);
        assertThat(latest.path("messages")).containsExactly(reply);
        assertThat(latest.path("has_more").asBoolean()).isTrue();
        assertThat(get(path + "?before=2", bob).path("messages")).containsExactly(original);
        assertThat(get(path + "?after=1", bob).path("messages")).containsExactly(reply);
        assertThat(get(path + "?after=2", alice).path("messages")).isEmpty();
        assertThat(get(path, alice).path("messages")).containsExactly(original, reply);
        assertThat(send("GET", path, carol, null).statusCode()).isEqualTo(404);
        assertThat(send("POST", path, carol, draft).statusCode()).isEqualTo(404);
    }

    @Test
    void readCursorsOnlyAdvanceAndUnreadCountsOnlyIncomingMessages() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");
        befriend(alice, bob);
        String path = conversationPath(alice, bob);

        var first = message(path, alice, "one");
        message(path, bob, "reply");
        var latest = message(path, alice, "three");
        var bobRecent = get(CONVERSATIONS, bob).get(0);
        assertThat(bobRecent.path("last_message")).isEqualTo(latest);
        assertThat(bobRecent.path("unread_count").asLong()).isEqualTo(2);
        assertThat(get(CONVERSATIONS, alice).get(0).path("unread_count").asLong()).isEqualTo(1);

        assertThat(send("PUT", path + "/read", carol, Map.of("cursor", 1)).statusCode()).isEqualTo(404);
        assertThat(send("PUT", path + "/read", bob, Map.of("cursor", 999)).statusCode()).isEqualTo(400);
        assertThat(read(path, bob, first.path("cursor").asLong())).isEqualTo(1);
        assertThat(get(CONVERSATIONS, bob).get(0).path("unread_count").asLong()).isEqualTo(1);
        assertThat(read(path, bob, latest.path("cursor").asLong())).isEqualTo(3);
        assertThat(read(path, bob, 1)).isEqualTo(3);
        assertThat(get(CONVERSATIONS, bob).get(0).path("unread_count").asLong()).isZero();
        assertThat(get(CONVERSATIONS, alice).get(0).path("unread_count").asLong()).isEqualTo(1);
    }

    @Test
    void historySurvivesDeletionAndBlockingAndRefriendingReusesTheConversation() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");
        befriend(alice, bob);
        String path = conversationPath(alice, bob);
        var original = message(path, alice, "before the friendship ended");

        assertThat(send("DELETE", "/api/messenger/friends/" + alice, bob, null).statusCode()).isEqualTo(204);
        assertReadOnlyHistory(path, alice, bob, original);
        befriend(bob, alice);
        assertThat(conversationPath(bob, alice)).isEqualTo(path);
        assertThat(send("PUT", "/api/messenger/blocks/" + bob, alice, null).statusCode()).isEqualTo(204);
        assertReadOnlyHistory(path, alice, bob, original);
        assertThat(send("GET", path + "/messages", carol, null).statusCode()).isEqualTo(404);

        assertThat(send("DELETE", "/api/messenger/blocks/" + bob, alice, null).statusCode()).isEqualTo(204);
        assertReadOnlyHistory(path, alice, bob, original);
        befriend(alice, bob);
        assertThat(conversationPath(alice, bob)).isEqualTo(path);
        assertThat(conversationPath(bob, alice)).isEqualTo(path);
        var followup = message(path, bob, "after refriending");
        assertThat(followup.path("cursor").asLong()).isEqualTo(2);
        assertThat(get(path + "/messages", alice).path("messages")).containsExactly(original, followup);
    }

    private void assertReadOnlyHistory(String path, String alice, String bob, JsonNode original) throws Exception {
        for (String participant : new String[]{alice, bob}) {
            assertThat(get(CONVERSATIONS, participant).get(0).path("can_send").asBoolean()).isFalse();
            assertThat(get(path + "/messages", participant).path("messages")).containsExactly(original);
            var draft = Map.of("client_message_id", UUID.randomUUID().toString(), "text", "cannot send");
            assertThat(send("POST", path + "/messages", participant, draft).statusCode()).isEqualTo(403);
        }
    }

    private JsonNode message(String path, String sender, String text) throws Exception {
        return ok(send("POST", path + "/messages", sender,
                Map.of("client_message_id", UUID.randomUUID().toString(), "text", text)));
    }

    private long read(String path, String actor, long cursor) throws Exception {
        return ok(send("PUT", path + "/read", actor, Map.of("cursor", cursor))).path("read_cursor").asLong();
    }

    private String conversationPath(String actor, String peer) throws Exception {
        return CONVERSATIONS + "/" + ok(send("POST", CONVERSATIONS, actor, Map.of("user_id", peer)))
                .path("id").asText();
    }

    private void befriend(String sender, String recipient) throws Exception {
        String id = ok(send("POST", REQUESTS, sender, Map.of("user_id", recipient))).path("id").asText();
        ok(send("POST", REQUESTS + "/" + id + "/accept", recipient, null));
    }

    private JsonNode get(String path, String actor) throws Exception {
        return ok(send("GET", path, actor, null));
    }

    private HttpResponse<String> send(String method, String path, String actor, Object data) throws Exception {
        return http.send(request(method, path, actor, data), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String method, String path, String actor, Object data) throws IOException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Cookie", "introduceai_session=" + actor)
                .header("X-Messenger-User-Id", actor);
        var body = HttpRequest.BodyPublishers.noBody();
        if (data != null) {
            request.header("Content-Type", "application/json");
            body = HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(data));
        }
        return request.method(method, body).build();
    }

    private static JsonNode ok(HttpResponse<String> response) throws IOException {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static String account(String username) {
        String id = UUID.randomUUID().toString();
        ACCOUNTS.put(id, username);
        return id;
    }

    private static HttpServer startWebsite() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/auth/session", exchange -> {
                var cookie = exchange.getRequestHeaders().getFirst("Cookie");
                var id = cookie == null ? "" : cookie.replaceFirst("^introduceai_session=", "");
                respond(exchange, id);
            });
            server.createContext("/api/auth/users/", exchange ->
                    respond(exchange, exchange.getRequestURI().getPath().substring("/api/auth/users/".length())));
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void respond(HttpExchange exchange, String id) throws IOException {
        var username = ACCOUNTS.get(id);
        var body = JSON.writeValueAsBytes(username == null ? Map.of() : Map.of(
                "authenticated", true, "user_id", id, "username", username, "expires_at", 4_102_444_800L));
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(username == null ? 404 : 200, body.length);
            exchange.getResponseBody().write(body);
        }
    }
}
