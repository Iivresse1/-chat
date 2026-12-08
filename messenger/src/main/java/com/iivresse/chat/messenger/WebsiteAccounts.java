package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

@Component
final class WebsiteAccounts {
    private static final Pattern USER_ID = Pattern.compile("[a-zA-Z0-9_-]{1,256}");

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json;
    private final String baseUrl;
    private final String cookieName;

    WebsiteAccounts(ObjectMapper json, @Value("${messenger.website-url}") String websiteUrl,
                    @Value("${messenger.website-cookie}") String cookieName) {
        this.json = json;
        this.cookieName = cookieName;
        URI base = URI.create(websiteUrl);
        if (!("https".equals(base.getScheme()) || "http".equals(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("MESSENGER_WEBSITE_URL must be an HTTP(S) base URL");
        }
        baseUrl = websiteUrl.replaceAll("/+$", "");
    }

    WebsiteSession session(String cookie) throws IOException, InterruptedException {
        var response = get("/api/auth/session", cookie);
        if (response.statusCode() == 401) {
            return null;
        }
        if (response.statusCode() != 200) {
            throw new IOException("Website session lookup failed");
        }

        JsonNode body = json.readTree(response.body());
        if (body == null || !body.path("authenticated").isBoolean()) {
            throw new IOException("Invalid website session response");
        }
        if (!body.get("authenticated").booleanValue()) {
            return null;
        }
        JsonNode id = body.path("user_id");
        JsonNode username = body.path("username");
        JsonNode expiry = body.path("expires_at");
        if (!isValidUserId(id.textValue())
                || !username.isTextual() || username.textValue().isBlank()
                || !expiry.isNumber() || !Double.isFinite(expiry.doubleValue())) {
            throw new IOException("Invalid authenticated website session");
        }
        Instant now = Instant.now();
        if (expiry.doubleValue() <= now.getEpochSecond() + now.getNano() / 1_000_000_000.0) {
            return null;
        }
        return new WebsiteSession(id.textValue(), username.textValue());
    }

    static boolean isValidUserId(String userId) {
        return userId != null && USER_ID.matcher(userId).matches();
    }

    String requireUsername(String userId, String cookie) {
        DirectoryUser user;
        try {
            user = user(userId, cookie);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, exception);
        } catch (IOException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, null, exception);
        }
        if (user.status() != 200) {
            throw new ResponseStatusException(HttpStatusCode.valueOf(user.status()));
        }
        return user.username();
    }

    private DirectoryUser user(String userId, String cookie) throws IOException, InterruptedException {
        var response = get("/api/auth/users/" + userId, cookie);
        if (response.statusCode() == 401 || response.statusCode() == 404) {
            return new DirectoryUser(response.statusCode(), null);
        }
        if (response.statusCode() != 200) {
            throw new IOException("Website user lookup failed");
        }

        JsonNode body = json.readTree(response.body());
        if (body == null || !userId.equals(body.path("user_id").textValue())
                || !body.path("username").isTextual() || body.path("username").textValue().isBlank()) {
            throw new IOException("Invalid website user response");
        }
        return new DirectoryUser(200, body.path("username").textValue());
    }

    private HttpResponse<byte[]> get(String path, String cookie) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(3))
                .header("Accept", "application/json")
                .header("Cookie", cookieName + "=" + cookie)
                .GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    private record DirectoryUser(int status, String username) {}
}
