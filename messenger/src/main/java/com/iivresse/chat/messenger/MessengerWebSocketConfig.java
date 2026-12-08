package com.iivresse.chat.messenger;

import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.WebUtils;

import java.util.Map;

@Configuration
@EnableScheduling
@EnableWebSocket
class MessengerWebSocketConfig implements WebSocketConfigurer {
    static final String PATH = "/ws/messenger";
    private final MessengerSocket socket;

    MessengerWebSocketConfig(MessengerSocket socket) {
        this.socket = socket;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(socket, PATH).addInterceptors(new WebsiteHandshake());
    }

    private static class WebsiteHandshake implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                       Map<String, Object> attributes) {
            var origins = request.getHeaders().get(HttpHeaders.ORIGIN);
            if (origins == null || origins.size() != 1 || !sameOrigin(request)) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
            var servlet = ((ServletServerHttpRequest) request).getServletRequest();
            var session = (WebsiteSession) servlet.getAttribute(WebsiteSession.REQUEST_ATTRIBUTE);
            if (session == null) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            String[] expected = servlet.getParameterValues("user_id");
            if (expected == null || expected.length != 1) {
                response.setStatusCode(HttpStatus.BAD_REQUEST);
                return false;
            }
            if (!session.userId().equals(expected[0])) {
                response.setStatusCode(HttpStatus.CONFLICT);
                return false;
            }
            attributes.put(WebsiteSession.REQUEST_ATTRIBUTE, session);
            attributes.put(WebsiteSessionFilter.COOKIE_ATTRIBUTE, servlet.getAttribute(WebsiteSessionFilter.COOKIE_ATTRIBUTE));
            return true;
        }

        private boolean sameOrigin(ServerHttpRequest request) {
            try {
                return WebUtils.isSameOrigin(request);
            } catch (IllegalArgumentException exception) {
                return false;
            }
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                   Exception exception) {
        }
    }
}
