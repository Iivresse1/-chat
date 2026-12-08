package com.iivresse.chat.messenger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;

@Component
final class WebsiteSessionFilter extends OncePerRequestFilter {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final ObjectMapper json;
    private final URI sessionUrl;
    private final String cookieName;

    WebsiteSessionFilter(ObjectMapper json, @Value("${messenger.website-url}") String websiteUrl,
                         @Value("${messenger.website-cookie}") String cookieName) {
        this.json = json;
        this.cookieName = cookieName;
        URI base = URI.create(websiteUrl);
        if (!("https".equals(base.getScheme()) || "http".equals(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("MESSENGER_WEBSITE_URL must be an HTTP(S) base URL");
        }
        sessionUrl = URI.create(websiteUrl.replaceAll("/+$", "") + "/api/auth/session");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/messenger/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        String cookie = sessionCookie(request.getCookies());
        if (cookie == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        WebsiteSession session;
        try {
            session = resolve(cookie);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        } catch (IOException exception) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return;
        }
        if (session == null) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        String expectedUser = request.getHeader("X-Messenger-User-Id");
        boolean readOnly = "GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod());
        if (expectedUser == null && !readOnly) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            return;
        }
        if (expectedUser != null && !expectedUser.equals(session.userId())) {
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            return;
        }
        request.setAttribute(WebsiteSession.REQUEST_ATTRIBUTE, session);
        chain.doFilter(request, response);
    }

    private WebsiteSession resolve(String cookie) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(sessionUrl)
                .timeout(Duration.ofSeconds(3))
                .header("Accept", "application/json")
                .header("Cache-Control", "no-cache, no-store")
                .header("Cookie", cookieName + "=" + cookie)
                .GET().build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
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
        if (!id.isTextual() || !id.textValue().matches("[!-~]{1,256}")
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

    private String sessionCookie(Cookie[] cookies) {
        String result = null;
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (cookieName.equals(cookie.getName())) {
                    if (result != null || !cookie.getValue().matches("[!#-+\\--:<-\\[\\]-~]{1,4096}")) {
                        return null;
                    }
                    result = cookie.getValue();
                }
            }
        }
        return result;
    }
}
