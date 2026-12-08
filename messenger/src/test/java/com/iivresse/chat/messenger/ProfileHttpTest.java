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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ProfileHttpTest {
    private static final String PROFILE = "/api/messenger/profile";
    private static final String ALICE = UUID.randomUUID().toString();
    private static final String BOB = UUID.randomUUID().toString();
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
            case "introduceai_session=bob" -> websiteIdentity(BOB, "Bob", 4_102_444_800L);
            default -> "{\"authenticated\":false}";
        };
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        try (exchange) {
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static String websiteIdentity(String id, String username, long expiry) {
        return """
                {"authenticated":true,"user_id":"%s","username":"%s","expires_at":%d}
                """.formatted(id, username, expiry);
    }
}
