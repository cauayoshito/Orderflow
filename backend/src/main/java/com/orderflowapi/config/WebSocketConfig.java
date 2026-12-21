package com.orderflowapi.config;

import com.orderflowapi.security.StompAuthChannelInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

import java.util.Arrays;

/**
 * STOMP-over-WebSocket configuration.
 *
 * <ul>
 *   <li>Clients connect (with SockJS fallback) at {@code /ws}.</li>
 *   <li>An in-memory simple broker relays messages on destinations prefixed
 *       with {@code /topic} (e.g. {@code /topic/orders/{id}}).</li>
 *   <li>Messages bound for {@code @MessageMapping} handlers use the
 *       {@code /app} prefix.</li>
 * </ul>
 *
 * Allowed browser origins are read from {@code websocket.allowed-origin}.
 *
 * <p>Every inbound STOMP frame goes through {@link StompAuthChannelInterceptor}:
 * CONNECT needs a valid JWT, and a client may only subscribe to (or ask for)
 * the status of its own orders; ADMIN may follow any order.</p>
 */
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    @Value("${websocket.allowed-origin:http://localhost:3000}")
    private String allowedOrigin;

    private final StompAuthChannelInterceptor stompAuthChannelInterceptor;

    public WebSocketConfig(StompAuthChannelInterceptor stompAuthChannelInterceptor) {
        this.stompAuthChannelInterceptor = stompAuthChannelInterceptor;
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(stompAuthChannelInterceptor);
    }

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        String[] origins = Arrays.stream(allowedOrigin.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns(origins)
                .withSockJS();
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry config) {
        config.enableSimpleBroker("/topic");
        config.setApplicationDestinationPrefixes("/app");
    }
}
