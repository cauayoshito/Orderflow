package com.orderflowapi.config;

import com.orderflowapi.entity.Customer;
import com.orderflowapi.entity.Order;
import com.orderflowapi.entity.OrderStatus;
import com.orderflowapi.entity.Role;
import com.orderflowapi.entity.User;
import com.orderflowapi.repository.CustomerRepository;
import com.orderflowapi.repository.OrderRepository;
import com.orderflowapi.repository.RoleRepository;
import com.orderflowapi.repository.UserRepository;
import com.orderflowapi.security.CustomUserDetailsService;
import com.orderflowapi.security.JwtService;
import com.orderflowapi.service.OrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.messaging.simp.stomp.StompFrameHandler;
import org.springframework.messaging.simp.stomp.StompHeaders;
import org.springframework.messaging.simp.stomp.StompSession;
import org.springframework.messaging.simp.stomp.StompSessionHandlerAdapter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;
import org.springframework.web.socket.sockjs.client.SockJsClient;
import org.springframework.web.socket.sockjs.client.WebSocketTransport;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * End-to-end tests of the STOMP security rules over a real SockJS/WebSocket
 * connection: CONNECT needs a valid JWT, a customer can only follow their own
 * orders, ADMIN can follow any order, and nobody can publish straight to a
 * {@code /topic}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WebSocketJwtSecurityTest {

    private static final long TIMEOUT_SECONDS = 5;
    /** How long to wait to be sure a message did NOT arrive. */
    private static final long SILENCE_MS = 1500;

    @LocalServerPort
    private int port;

    @Autowired
    private JwtService jwtService;
    @Autowired
    private CustomUserDetailsService userDetailsService;
    @Autowired
    private OrderService orderService;
    @Autowired
    private OrderRepository orderRepository;
    @Autowired
    private CustomerRepository customerRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private RoleRepository roleRepository;

    private WebSocketStompClient stompClient;
    private final String suffix = UUID.randomUUID().toString().substring(0, 8);

    private Customer ownerCustomer;
    private Customer otherCustomer;
    private User owner;
    private User other;
    private User admin;
    private Order order;

    @BeforeEach
    void setUp() {
        stompClient = new WebSocketStompClient(
                new SockJsClient(List.of(new WebSocketTransport(new StandardWebSocketClient()))));

        Role clienteRole = role("ROLE_CLIENTE");
        Role adminRole = role("ROLE_ADMIN");

        ownerCustomer = customerRepository.save(customer("owner"));
        otherCustomer = customerRepository.save(customer("other"));
        owner = userRepository.save(login("owner", ownerCustomer, clienteRole));
        other = userRepository.save(login("other", otherCustomer, clienteRole));
        admin = userRepository.save(login("admin", null, adminRole));
        order = orderRepository.save(new Order(ownerCustomer));
    }

    @AfterEach
    void tearDown() {
        stompClient.stop();
        orderRepository.deleteById(order.getId());
        userRepository.deleteAll(List.of(owner, other, admin));
        customerRepository.deleteAll(List.of(ownerCustomer, otherCustomer));
    }

    @Test
    void connectWithoutToken_isRejected() {
        assertThatThrownBy(() -> connect(null)).isInstanceOf(ExecutionException.class);
    }

    @Test
    void connectWithInvalidToken_isRejected() {
        assertThatThrownBy(() -> connect("Bearer not-a-valid-jwt")).isInstanceOf(ExecutionException.class);
    }

    @Test
    void owner_receivesStatusChangesOfOwnOrder() throws Exception {
        StompSession session = connect(bearer(owner)).session;
        BlockingQueue<String> received = subscribe(session, "/topic/orders/" + order.getId());
        // Asking for the current status (SEND to /app) proves the subscription is active.
        session.send("/app/orders/track/" + order.getId(), new byte[0]);
        assertThat(received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).contains("\"status\":\"PENDING\"");

        orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED);

        assertThat(received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).contains("\"status\":\"CONFIRMED\"");
    }

    @Test
    void anotherCustomer_cannotSubscribeToSomeoneElsesOrder() throws Exception {
        Connection connection = connect(bearer(other));
        BlockingQueue<String> received = subscribe(connection.session, "/topic/orders/" + order.getId());

        assertThat(connection.errors.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                .as("server answers the forbidden SUBSCRIBE with a STOMP ERROR frame")
                .isNotNull();

        orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED);
        assertThat(received.poll(SILENCE_MS, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void anotherCustomer_cannotRequestStatusOfSomeoneElsesOrder() throws Exception {
        StompSession ownerSession = connect(bearer(owner)).session;
        BlockingQueue<String> ownerReceived = subscribe(ownerSession, "/topic/orders/" + order.getId());
        ownerSession.send("/app/orders/track/" + order.getId(), new byte[0]);
        assertThat(ownerReceived.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNotNull();

        Connection intruder = connect(bearer(other));
        intruder.session.send("/app/orders/track/" + order.getId(), new byte[0]);

        assertThat(intruder.errors.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNotNull();
        assertThat(ownerReceived.poll(SILENCE_MS, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void nobody_canPublishStraightToATopic() throws Exception {
        StompSession ownerSession = connect(bearer(owner)).session;
        BlockingQueue<String> ownerReceived = subscribe(ownerSession, "/topic/orders/" + order.getId());
        ownerSession.send("/app/orders/track/" + order.getId(), new byte[0]);
        assertThat(ownerReceived.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNotNull();

        // Even the owner may not inject a status into the topic.
        Connection forger = connect(bearer(owner));
        forger.session.send("/topic/orders/" + order.getId(),
                ("{\"orderId\":" + order.getId() + ",\"status\":\"DELIVERED\"}").getBytes(StandardCharsets.UTF_8));

        assertThat(forger.errors.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).isNotNull();
        assertThat(ownerReceived.poll(SILENCE_MS, TimeUnit.MILLISECONDS)).isNull();
    }

    @Test
    void admin_canFollowAnyOrder() throws Exception {
        StompSession session = connect(bearer(admin)).session;
        BlockingQueue<String> received = subscribe(session, "/topic/orders/" + order.getId());
        session.send("/app/orders/track/" + order.getId(), new byte[0]);

        assertThat(received.poll(TIMEOUT_SECONDS, TimeUnit.SECONDS)).contains("\"status\":\"PENDING\"");
    }

    // --- helpers -----------------------------------------------------------

    private record Connection(StompSession session, BlockingQueue<String> errors) {
    }

    private Connection connect(String authorization) throws Exception {
        StompHeaders connectHeaders = new StompHeaders();
        if (authorization != null) {
            connectHeaders.add("Authorization", authorization);
        }
        BlockingQueue<String> errors = new LinkedBlockingQueue<>();
        StompSession session = stompClient.connectAsync(
                        "http://localhost:" + port + "/ws", new WebSocketHttpHeaders(), connectHeaders,
                        new StompSessionHandlerAdapter() {
                            @Override
                            public void handleFrame(StompHeaders headers, Object payload) {
                                errors.add(String.valueOf(headers.getFirst("message")));
                            }

                            @Override
                            public void handleTransportError(StompSession s, Throwable exception) {
                                errors.add("transport: " + exception);
                            }
                        })
                .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        return new Connection(session, errors);
    }

    private static BlockingQueue<String> subscribe(StompSession session, String destination) {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        session.subscribe(destination, new StompFrameHandler() {
            @Override
            public Type getPayloadType(StompHeaders headers) {
                return byte[].class;
            }

            @Override
            public void handleFrame(StompHeaders headers, Object payload) {
                received.add(new String((byte[]) payload, StandardCharsets.UTF_8));
            }
        });
        return received;
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(userDetailsService.loadUserByUsername(user.getUsername()));
    }

    private Role role(String name) {
        return roleRepository.findByName(name).orElseGet(() -> roleRepository.save(new Role(name)));
    }

    private Customer customer(String name) {
        Customer c = new Customer();
        c.setName(name);
        c.setEmail(name + "-" + suffix + "@ws-test.example.com");
        return c;
    }

    private User login(String name, Customer customer, Role role) {
        User u = new User(name + "-" + suffix, "not-used", name + "-" + suffix + "@ws-login.example.com");
        u.setCustomer(customer);
        u.setRoles(Set.of(role));
        return u;
    }
}
