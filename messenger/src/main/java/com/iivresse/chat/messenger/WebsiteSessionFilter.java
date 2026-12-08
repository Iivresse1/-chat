package com.iivresse.chat.messenger;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
final class WebsiteSessionFilter extends OncePerRequestFilter {
    static final String COOKIE_ATTRIBUTE = "messenger.websiteCookie";
    private final WebsiteAccounts website;
    private final String cookieName;

    WebsiteSessionFilter(WebsiteAccounts website, @Value("${messenger.website-cookie}") String cookieName) {
        this.website = website;
        this.cookieName = cookieName;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !path.startsWith("/api/messenger/") && !MessengerWebSocketConfig.PATH.equals(path);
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
            session = website.session(cookie);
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
        request.setAttribute(COOKIE_ATTRIBUTE, cookie);
        chain.doFilter(request, response);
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
