package com.orderflowapi.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.orderflowapi.dto.CreatePaymentIntentRequest;
import com.orderflowapi.dto.CreatePaymentIntentResponse;
import com.orderflowapi.entity.Customer;
import com.orderflowapi.entity.Order;
import com.orderflowapi.entity.User;
import com.orderflowapi.repository.CustomerRepository;
import com.orderflowapi.repository.OrderRepository;
import com.orderflowapi.repository.UserRepository;
import com.orderflowapi.service.PaymentService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Tests for {@link PaymentController}.  The Stripe API call is mocked via a
 * {@link PaymentService} mock; webhook signature verification runs for real
 * against an invalid signature.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
public class PaymentControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private PaymentService paymentService;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private OrderRepository orderRepository;

    private Customer owner;
    private Customer stranger;
    private User ownerLogin;
    private User strangerLogin;
    private Order order;

    @BeforeEach
    void setUp() {
        owner = customerRepository.save(newCustomer("payer"));
        stranger = customerRepository.save(newCustomer("stranger"));
        ownerLogin = userRepository.save(newLogin("payer-login", owner));
        strangerLogin = userRepository.save(newLogin("stranger-login", stranger));
        order = orderRepository.save(new Order(owner));
    }

    @AfterEach
    void tearDown() {
        orderRepository.deleteById(order.getId());
        userRepository.deleteById(ownerLogin.getId());
        userRepository.deleteById(strangerLogin.getId());
        customerRepository.deleteById(owner.getId());
        customerRepository.deleteById(stranger.getId());
    }

    @Test
    @WithMockUser(username = "payer-login", roles = {"CLIENTE"})
    void createIntent_validOrder_returnsClientSecret() throws Exception {
        when(paymentService.createPaymentIntent(anyLong()))
                .thenReturn(new CreatePaymentIntentResponse("cs_test_123_secret", "pk_test_dummy"));

        CreatePaymentIntentRequest request = new CreatePaymentIntentRequest();
        request.setOrderId(order.getId());

        mockMvc.perform(post("/api/payment/create-intent")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clientSecret", is(notNullValue())))
                .andExpect(jsonPath("$.clientSecret", is("cs_test_123_secret")))
                .andExpect(jsonPath("$.publishableKey", is("pk_test_dummy")));
    }

    @Test
    @WithMockUser(username = "stranger-login", roles = {"CLIENTE"})
    void createIntent_anotherCustomersOrder_returnsNotFound_andNeverCallsStripe() throws Exception {
        CreatePaymentIntentRequest request = new CreatePaymentIntentRequest();
        request.setOrderId(order.getId());

        mockMvc.perform(post("/api/payment/create-intent")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isNotFound());

        verify(paymentService, never()).createPaymentIntent(anyLong());
    }

    @Test
    void webhook_invalidSignature_returnsBadRequest() throws Exception {
        String payload = "{\"id\":\"evt_test\",\"type\":\"payment_intent.succeeded\"}";

        mockMvc.perform(post("/api/payment/webhook")
                        .header("Stripe-Signature", "t=12345,v1=deadbeefdeadbeef")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest());
    }

    private static Customer newCustomer(String name) {
        Customer c = new Customer();
        c.setName(name);
        c.setEmail(name + "-payment-test@example.com");
        return c;
    }

    private static User newLogin(String username, Customer customer) {
        User u = new User(username, "not-used", username + "@payment-test.example.com");
        u.setCustomer(customer);
        return u;
    }
}
