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
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FriendsHttpTest {
    private static final String REQUESTS = "/api/messenger/friend-requests";
    private static final Map<String, Account> ACCOUNTS = new ConcurrentHashMap<>();
    private static final HttpServer WEBSITE = startWebsite();
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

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
    void eitherFriendCanDeleteTheRelationshipAndBothCanApplyAgain() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var original = payload(send(alice, bob.id()), 200);
        String accept = REQUESTS + "/" + original.path("id").asText() + "/accept";
        payload(post(accept, bob, ""), 200);

        String friendship = "/api/messenger/friends/" + alice.id();
        assertThat(client.send(request(friendship, bob).DELETE().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
        assertThat(client.send(request(friendship, bob).DELETE().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(204);
        assertThat(payload(get("/api/messenger/friends", alice), 200)).isEmpty();
        assertThat(payload(get("/api/messenger/friends", bob), 200)).isEmpty();
        assertThat(payload(post(accept, bob, ""), 200).path("status").asText()).isEqualTo("accepted");
        assertThat(payload(get("/api/messenger/friends", bob), 200)).isEmpty();
        assertThat(payload(send(bob, alice.id()), 200).path("id")).isNotEqualTo(original.path("id"));
    }

    @Test
    void reciprocalBlocksArePrivateAndOnlyTheirOwnersCanRemoveThem() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");
        var pending = payload(send(alice, bob.id()), 200);
        String accept = REQUESTS + "/" + pending.path("id").asText() + "/accept";

        assertThat(changeBlock("PUT", bob, alice.id()).statusCode()).isEqualTo(204);
        assertThat(changeBlock("PUT", bob, alice.id()).statusCode()).isEqualTo(204);
        assertThat(payload(get(REQUESTS, bob), 200).path("incoming")).isEmpty();
        assertThat(payload(get(REQUESTS, alice), 200).path("outgoing")).isEmpty();
        assertThat(post(accept, bob, "").statusCode()).isEqualTo(409);
        assertThat(send(alice, bob.id()).statusCode()).isEqualTo(409);
        assertThat(send(bob, alice.id()).statusCode()).isEqualTo(409);

        assertThat(payload(get("/api/messenger/blocks", alice), 200)).isEmpty();
        assertThat(payload(get("/api/messenger/blocks", bob), 200)).hasSize(1);
        assertThat(payload(get("/api/messenger/blocks", bob), 200).get(0).path("user_id").asText())
                .isEqualTo(alice.id());
        assertThat(changeBlock("PUT", alice, bob.id()).statusCode()).isEqualTo(204);
        assertThat(changeBlock("DELETE", carol, bob.id()).statusCode()).isEqualTo(204);
        assertThat(changeBlock("DELETE", bob, alice.id()).statusCode()).isEqualTo(204);
        assertThat(send(alice, bob.id()).statusCode()).isEqualTo(409);
        assertThat(send(bob, alice.id()).statusCode()).isEqualTo(409);
        assertThat(changeBlock("DELETE", alice, bob.id()).statusCode()).isEqualTo(204);
        assertThat(post(accept, bob, "").statusCode()).isEqualTo(409);
        assertThat(payload(get("/api/messenger/friends", alice), 200)).isEmpty();
        var fresh = payload(send(bob, alice.id()), 200);
        assertThat(fresh.path("id")).isNotEqualTo(pending.path("id"));
        payload(post(REQUESTS + "/" + fresh.path("id").asText() + "/accept", alice, ""), 200);
        assertThat(changeBlock("PUT", alice, bob.id()).statusCode()).isEqualTo(204);
        assertThat(payload(get("/api/messenger/friends", alice), 200)).isEmpty();
        assertThat(payload(get("/api/messenger/friends", bob), 200)).isEmpty();
    }

    @Test
    void concurrentApplicationAndBlockLeaveNoPendingRequestAfterUnblocking() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var apply = client.sendAsync(postRequest(REQUESTS, alice, target(bob.id())),
                HttpResponse.BodyHandlers.ofString());
        var block = client.sendAsync(request("/api/messenger/blocks/" + alice.id(), bob)
                .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());

        var application = apply.join();
        assertThat(application.statusCode()).isIn(200, 409);
        assertThat(block.join().statusCode()).isEqualTo(204);
        assertThat(changeBlock("DELETE", bob, alice.id()).statusCode()).isEqualTo(204);
        assertThat(payload(get(REQUESTS, bob), 200).path("incoming")).isEmpty();
        if (application.statusCode() == 200) {
            String requestId = payload(application, 200).path("id").asText();
            assertThat(post(REQUESTS + "/" + requestId + "/accept", bob, "").statusCode()).isEqualTo(409);
        }
        assertThat(payload(send(alice, bob.id()), 200).path("status").asText()).isEqualTo("pending");
    }

    @Test
    void validatesBlockTargetAndRequiresWebsiteSession() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        assertThat(changeBlock("PUT", alice, alice.id()).statusCode()).isEqualTo(400);
        assertThat(changeBlock("PUT", alice, UUID.randomUUID().toString()).statusCode()).isEqualTo(404);
        assertThat(changeBlock("PUT", null, bob.id()).statusCode()).isEqualTo(401);
        assertThat(get("/api/messenger/blocks", null).statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> changeBlock(String method, Account actor, String targetId) throws Exception {
        var request = request("/api/messenger/blocks/" + targetId, actor)
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void applicationUsesVerifiedWebsiteNamesAndIsVisibleOnlyToItsParticipants() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");

        var application = payload(send(alice, bob.id()), 200);
        assertThat(application.path("sender_id").asText()).isEqualTo(alice.id());
        assertThat(application.path("recipient_id").asText()).isEqualTo(bob.id());
        assertThat(application.path("recipient_username").asText()).isEqualTo("bob");
        assertThat(application.path("status").asText()).isEqualTo("pending");
        assertThat(payload(get(REQUESTS, alice), 200).path("outgoing").get(0)).isEqualTo(application);
        assertThat(payload(get(REQUESTS, bob), 200).path("incoming").get(0)).isEqualTo(application);
        var unrelated = payload(get(REQUESTS, carol), 200);
        assertThat(unrelated.path("incoming")).isEmpty();
        assertThat(unrelated.path("outgoing")).isEmpty();
    }

    @Test
    void onlyTheRecipientCanAcceptAndParallelAcceptsCreateOneFriendship() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var carol = account("carol");
        var application = payload(send(alice, bob.id()), 200);
        String accept = REQUESTS + "/" + application.path("id").asText() + "/accept";

        assertThat(post(accept, alice, "").statusCode()).isEqualTo(404);
        assertThat(post(accept, carol, "").statusCode()).isEqualTo(404);

        var first = client.sendAsync(postRequest(accept, bob, ""), HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(postRequest(accept, bob, ""), HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(first, second).join();
        var accepted = payload(first.join(), 200);
        assertThat(accepted.path("status").asText()).isEqualTo("accepted");
        assertThat(payload(second.join(), 200)).isEqualTo(accepted);

        assertThat(payload(get(REQUESTS, bob), 200).path("incoming")).isEmpty();
        assertThat(payload(get(REQUESTS, alice), 200).path("outgoing")).isEmpty();
        var aliceFriends = payload(get("/api/messenger/friends", alice), 200);
        var bobFriends = payload(get("/api/messenger/friends", bob), 200);
        assertThat(aliceFriends).hasSize(1);
        assertThat(aliceFriends.get(0).path("user_id").asText()).isEqualTo(bob.id());
        assertThat(bobFriends).hasSize(1);
        assertThat(bobFriends.get(0).path("user_id").asText()).isEqualTo(alice.id());
        assertThat(payload(get("/api/messenger/friends", carol), 200)).isEmpty();
        assertThat(send(alice, bob.id()).statusCode()).isEqualTo(409);
    }

    @Test
    void onlyTheRecipientCanRejectAndARejectedApplicationCanBeReplaced() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var application = payload(send(alice, bob.id()), 200);
        String path = REQUESTS + "/" + application.path("id").asText();
        assertThat(post(path + "/reject", alice, "").statusCode()).isEqualTo(404);
        var rejected = payload(post(path + "/reject", bob, ""), 200);
        assertThat(rejected.path("status").asText()).isEqualTo("rejected");
        assertThat(payload(post(path + "/reject", bob, ""), 200)).isEqualTo(rejected);
        assertThat(post(path + "/accept", bob, "").statusCode()).isEqualTo(409);
        assertThat(payload(get(REQUESTS, alice), 200).path("outgoing")).isEmpty();
        assertThat(payload(get(REQUESTS, bob), 200).path("incoming")).isEmpty();
        assertThat(payload(get("/api/messenger/friends", bob), 200)).isEmpty();
        assertThat(payload(send(alice, bob.id()), 200).path("id")).isNotEqualTo(application.path("id"));
    }

    @Test
    void crossedApplicationsPreserveOnePendingApplicationForItsRecipient() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        var first = client.sendAsync(postRequest(REQUESTS, alice, target(bob.id())), HttpResponse.BodyHandlers.ofString());
        var second = client.sendAsync(postRequest(REQUESTS, bob, target(alice.id())), HttpResponse.BodyHandlers.ofString());
        CompletableFuture.allOf(first, second).join();
        var pending = payload(first.join(), 200);
        assertThat(payload(second.join(), 200)).isEqualTo(pending);
        var sender = pending.path("sender_id").asText().equals(alice.id()) ? alice : bob;
        var recipient = sender == alice ? bob : alice;
        assertThat(payload(get(REQUESTS, sender), 200).path("outgoing")).hasSize(1);
        assertThat(payload(get(REQUESTS, recipient), 200).path("incoming")).hasSize(1);
        assertThat(payload(send(sender, recipient.id()), 200)).isEqualTo(pending);
        assertThat(payload(get("/api/messenger/friends", alice), 200)).isEmpty();
        assertThat(payload(get("/api/messenger/friends", bob), 200)).isEmpty();
    }

    @Test
    void rejectsUnverifiedTargetsAndStaleOrMissingSessionIdentity() throws Exception {
        var alice = account("alice");
        var bob = account("bob");
        assertThat(send(alice, alice.id()).statusCode()).isEqualTo(400);
        assertThat(send(alice, "../session").statusCode()).isEqualTo(400);
        assertThat(send(alice, UUID.randomUUID().toString()).statusCode()).isEqualTo(404);
        assertThat(post(REQUESTS, null, target(bob.id())).statusCode()).isEqualTo(401);
        assertThat(get("/api/messenger/friends", null).statusCode()).isEqualTo(401);
        var stale = request(REQUESTS, alice).setHeader("X-Messenger-User-Id", bob.id())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(target(bob.id()))).build();
        assertThat(client.send(stale, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(409);
        var missing = request(REQUESTS, null).header("Cookie", alice.cookie()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(target(bob.id()))).build();
        assertThat(client.send(missing, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(payload(get(REQUESTS, alice), 200).path("outgoing")).isEmpty();
    }

    private static String target(String id) throws IOException {
        return JSON.writeValueAsString(Map.of("user_id", id, "username", "untrusted"));
    }

    private HttpResponse<String> send(Account sender, String targetId) throws Exception {
        return post(REQUESTS, sender, target(targetId));
    }

    private HttpResponse<String> get(String path, Account actor) throws Exception {
        return client.send(request(path, actor).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Account actor, String body) throws Exception {
        return client.send(postRequest(path, actor, body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest postRequest(String path, Account actor, String body) {
        return request(path, actor).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private HttpRequest.Builder request(String path, Account actor) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (actor != null) {
            request.header("Cookie", actor.cookie() + "; unrelated=private")
                    .header("X-Messenger-User-Id", actor.id());
        }
        return request;
    }

    private static JsonNode payload(HttpResponse<String> response, int status) throws IOException {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return JSON.readTree(response.body());
    }

    private static Account account(String username) {
        var account = new Account(UUID.randomUUID().toString(), username);
        ACCOUNTS.put(account.cookie(), account);
        return account;
    }

    private static HttpServer startWebsite() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/auth/session", exchange -> {
                var account = authenticatedAccount(exchange);
                respond(exchange, account == null ? 401 : 200, account == null ? Map.of() : Map.of(
                        "authenticated", true, "user_id", account.id(), "username", account.username(),
                        "expires_at", 4_102_444_800L));
            });
            server.createContext("/api/auth/users/", exchange -> {
                var actor = authenticatedAccount(exchange);
                var user = ACCOUNTS.get("introduceai_session=" + exchange.getRequestURI().getPath()
                        .substring("/api/auth/users/".length()));
                if (actor == null) {
                    respond(exchange, 401, Map.of());
                } else if (user == null) {
                    respond(exchange, 404, Map.of());
                } else {
                    respond(exchange, 200, Map.of("user_id", user.id(), "username", user.username()));
                }
            });
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static Account authenticatedAccount(HttpExchange exchange) {
        var cookie = exchange.getRequestHeaders().getFirst("Cookie");
        return cookie == null ? null : ACCOUNTS.get(cookie);
    }

    private static void respond(HttpExchange exchange, int status, Map<String, ?> payload) throws IOException {
        byte[] body = JSON.writeValueAsString(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        try (exchange) {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private record Account(String id, String username) {
        String cookie() {
            return "introduceai_session=" + id;
        }
    }
}
