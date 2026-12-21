package com.orderflowapi.security;

import com.orderflowapi.repository.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.security.Principal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Authenticates and authorizes STOMP frames on the client inbound channel.
 *
 * <p>The SockJS/WebSocket handshake on {@code /ws} stays public because
 * browsers cannot send an {@code Authorization} header on it.  Instead:</p>
 * <ul>
 *   <li><b>CONNECT</b> must carry {@code Authorization: Bearer <jwt>} as a
 *       STOMP header.  The token is validated like the HTTP filter does and the
 *       resulting user is attached to the session.  Missing or invalid token
 *       → the frame is rejected (STOMP ERROR, no session).</li>
 *   <li><b>SUBSCRIBE</b> is only allowed to {@code /topic/orders/{id}}, and
 *       only for the order's owner or an ADMIN.</li>
 *   <li><b>SEND</b> is only allowed to {@code /app/orders/track/{id}}, with the
 *       same ownership rule.  Sending straight to {@code /topic/**} is denied,
 *       so a client cannot broadcast a fake status to other subscribers.</li>
 * </ul>
 */
@Component
public class StompAuthChannelInterceptor implements ChannelInterceptor {

    private static final Logger log = LoggerFactory.getLogger(StompAuthChannelInterceptor.class);

    private static final String BEARER = "Bearer ";
    private static final Pattern ORDER_TOPIC = Pattern.compile("^/topic/orders/(\\d+)$");
    private static final Pattern ORDER_TRACK = Pattern.compile("^/app/orders/track/(\\d+)$");

    private final JwtService jwtService;
    private final CustomUserDetailsService userDetailsService;
    private final CurrentUser currentUser;
    private final OrderRepository orderRepository;

    public StompAuthChannelInterceptor(JwtService jwtService,
                                       CustomUserDetailsService userDetailsService,
                                       CurrentUser currentUser,
                                       OrderRepository orderRepository) {
        this.jwtService = jwtService;
        this.userDetailsService = userDetailsService;
        this.currentUser = currentUser;
        this.orderRepository = orderRepository;
    }

    @Override
    public Message<?> preSend(Message<?> message, MessageChannel channel) {
        StompHeaderAccessor accessor = MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
        if (accessor == null || accessor.getCommand() == null) {
            return message;
        }
        StompCommand command = accessor.getCommand();
        switch (command) {
            case CONNECT -> accessor.setUser(authenticate(accessor.getFirstNativeHeader("Authorization")));
            case SUBSCRIBE -> authorizeOrderDestination(accessor, ORDER_TOPIC);
            case SEND -> authorizeOrderDestination(accessor, ORDER_TRACK);
            default -> { /* DISCONNECT, UNSUBSCRIBE, ACK...: nothing to check */ }
        }
        return message;
    }

    private Authentication authenticate(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith(BEARER)) {
            throw new AccessDeniedException("Missing Bearer token on STOMP CONNECT");
        }
        String token = authorizationHeader.substring(BEARER.length());
        String username = jwtService.extractUsername(token);
        if (username == null) {
            throw new AccessDeniedException("Invalid token on STOMP CONNECT");
        }
        UserDetails userDetails;
        try {
            userDetails = userDetailsService.loadUserByUsername(username);
        } catch (UsernameNotFoundException e) {
            throw new AccessDeniedException("Invalid token on STOMP CONNECT");
        }
        if (!jwtService.validateToken(token, userDetails)) {
            throw new AccessDeniedException("Invalid token on STOMP CONNECT");
        }
        return new UsernamePasswordAuthenticationToken(userDetails, null, userDetails.getAuthorities());
    }

    private void authorizeOrderDestination(StompHeaderAccessor accessor, Pattern allowed) {
        String destination = accessor.getDestination();
        Matcher matcher = destination == null ? null : allowed.matcher(destination);
        if (matcher == null || !matcher.matches()) {
            throw new AccessDeniedException("STOMP " + accessor.getCommand() + " not allowed to " + destination);
        }
        Long orderId = Long.valueOf(matcher.group(1));
        Authentication user = asAuthentication(accessor.getUser());
        if (!canAccessOrder(user, orderId)) {
            log.warn("STOMP {} to {} denied for {}", accessor.getCommand(), destination,
                    user != null ? user.getName() : "anonymous");
            throw new AccessDeniedException("Not allowed to access order " + orderId);
        }
    }

    private boolean canAccessOrder(Authentication user, Long orderId) {
        if (user == null) {
            return false;
        }
        if (currentUser.isAdmin(user)) {
            return true;
        }
        try {
            Long customerId = currentUser.requireCustomerId(user);
            return orderRepository.existsByIdAndCustomerId(orderId, customerId);
        } catch (ResponseStatusException e) {
            return false; // account without a customer profile
        }
    }

    private static Authentication asAuthentication(Principal principal) {
        return principal instanceof Authentication authentication ? authentication : null;
    }
}
