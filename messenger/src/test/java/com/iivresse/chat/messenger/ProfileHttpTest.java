package com.iivresse.chat.messenger;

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
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProfileHttpTest {
    private static final String PROFILE = "/api/messenger/profile";
    private static final String ALICE = UUID.randomUUID().toString();
    private static final String EDITOR = UUID.randomUUID().toString();
    private static final String AVATAR_OWNER = UUID.randomUUID().toString();
    private static final String BOB = UUID.randomUUID().toString();
    private static final AtomicBoolean REVOKED = new AtomicBoolean();
    private static final HttpServer WEBSITE = startWebsite();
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
    void profileUsesTheCurrentWebsiteAccount() throws Exception {
        var response = get(PROFILE, "alice");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains(ALICE, "\"nickname\":\"Alice\"", "\"avatar_url\":null");
        assertThat(response.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(get(PROFILE, "bob").body()).contains(BOB, "\"nickname\":\"Bob\"").doesNotContain(ALICE);
    }

    @Test
    void writesRequireTheCurrentAccountAndPersistOnlyForThatAccount() throws Exception {
        var stale = updateProfile("editor", BOB);
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(updateProfile("editor", EDITOR).statusCode()).isEqualTo(200);
        assertThat(get(PROFILE, "editor").body()).contains("Tea leaf", "Hello from Alice");
        assertThat(get(PROFILE, "bob").body()).doesNotContain("Tea leaf", "Hello from Alice");
    }

    @Test
    void avatarAcceptsOnlySupportedImagesAndRemainsPrivate() throws Exception {
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jLQAAAABJRU5ErkJggg==");
        assertThat(uploadAvatar("<svg/>".getBytes(StandardCharsets.UTF_8)).statusCode()).isEqualTo(415);
        assertThat(uploadAvatar(png).statusCode()).isEqualTo(200);
        var avatar = get(PROFILE + "/avatar", "avatar");
        assertThat(avatar.statusCode()).isEqualTo(200);
        assertThat(avatar.headers().firstValue("Content-Type")).contains("image/png");
        assertThat(get(PROFILE + "/avatar", "bob").statusCode()).isEqualTo(404);
        assertThat(get(PROFILE + "/avatar", null).statusCode()).isEqualTo(401);
    }

    @Test
    void sessionIsRecheckedAfterLogoutAndRejectsExpiredSessions() throws Exception {
        assertThat(get(PROFILE, "revocable").statusCode()).isEqualTo(200);
        REVOKED.set(true);
        assertThat(get(PROFILE, "revocable").statusCode()).isEqualTo(401);
        assertThat(get(PROFILE, "expired").statusCode()).isEqualTo(401);
        assertThat(get(PROFILE, null).statusCode()).isEqualTo(401);
        assertThat(get(PROFILE, "offline").statusCode()).isEqualTo(503);
    }

    @Test
    void browserStartsWithAnEmptyConversationPane() throws Exception {
        var page = get("/messenger/", null);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("id=\"messenger-sidebar\"", "id=\"messenger-profile\"",
                "<main id=\"messenger-pane\" aria-label=\"会话\"></main>");
        assertThat(get("/messenger/profile.js", null).statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> updateProfile(String cookie, String expectedId) throws Exception {
        return client.send(request(PROFILE, cookie)
                .header("Content-Type", "application/json")
                .header("X-Messenger-User-Id", expectedId)
                .PUT(HttpRequest.BodyPublishers.ofString("""
                        {"nickname":"Tea leaf","signature":"Hello from Alice"}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> uploadAvatar(byte[] image) throws Exception {
        return client.send(request(PROFILE + "/avatar", "avatar")
                .header("Content-Type", "image/png")
                .header("X-Messenger-User-Id", AVATAR_OWNER)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(image)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String session) throws Exception {
        return client.send(request(path, session).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder request(String path, String session) {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (session != null) {
            request.header("Cookie", "introduceai_session=" + session);
        }
        return request;
    }

    private static HttpServer startWebsite() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/auth/session", ProfileHttpTest::session);
            server.start();
            return server;
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void session(HttpExchange exchange) throws IOException {
        String body = switch (String.valueOf(exchange.getRequestHeaders().getFirst("Cookie"))) {
            case "introduceai_session=alice" -> websiteIdentity(ALICE, "Alice", 4_102_444_800L);
            case "introduceai_session=editor" -> websiteIdentity(EDITOR, "Editor", 4_102_444_800L);
            case "introduceai_session=avatar" -> websiteIdentity(AVATAR_OWNER, "Avatar owner", 4_102_444_800L);
            case "introduceai_session=bob" -> websiteIdentity(BOB, "Bob", 4_102_444_800L);
            case "introduceai_session=revocable" -> REVOKED.get()
                    ? "{\"authenticated\":false}" : websiteIdentity(ALICE, "Alice", 4_102_444_800L);
            case "introduceai_session=expired" -> websiteIdentity(ALICE, "Alice", 1);
            default -> "{\"authenticated\":false}";
        };
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        try (exchange) {
            int status = "introduceai_session=offline".equals(exchange.getRequestHeaders().getFirst("Cookie")) ? 500 : 200;
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String websiteIdentity(String id, String username, long expiry) {
        return """
                {"authenticated":true,"user_id":"%s","username":"%s","expires_at":%d}
                """.formatted(id, username, expiry);
    }
}
