package com.orderflowapi.controller;

import com.orderflowapi.entity.Customer;
import com.orderflowapi.entity.Order;
import com.orderflowapi.entity.OrderStatus;
import com.orderflowapi.entity.ProcessedStripeEvent;
import com.orderflowapi.repository.CustomerRepository;
import com.orderflowapi.repository.OrderRepository;
import com.orderflowapi.repository.ProcessedStripeEventRepository;
import com.orderflowapi.service.OrderService;
import com.stripe.Stripe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Idempotency and ordering guarantees of {@code POST /api/payment/webhook}.
 *
 * <p>Events are signed for real with the test webhook secret (same HMAC-SHA256
 * scheme Stripe uses), so signature verification runs unmocked.  The class is
 * deliberately not {@code @Transactional}: the webhook's own transaction must
 * commit for the idempotency record to be observable.</p>
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@ExtendWith(OutputCaptureExtension.class)
class StripeWebhookIdempotencyTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private ProcessedStripeEventRepository processedEventRepository;

    @SpyBean
    private OrderService orderService;

    @Value("${stripe.webhook-secret}")
    private String webhookSecret;

    private Customer customer;
    private Order order;

    @BeforeEach
    void setUp() {
        processedEventRepository.deleteAll();
        customer = new Customer();
        customer.setName("Webhook User");
        customer.setEmail("webhook-" + UUID.randomUUID() + "@example.com");
        customer = customerRepository.save(customer);
        order = orderRepository.save(new Order(customer));
    }

    @AfterEach
    void tearDown() {
        processedEventRepository.deleteAll();
        orderRepository.deleteById(order.getId());
        customerRepository.deleteById(customer.getId());
    }

    @Test
    void repeatedEvent_returns200_andIsNotReprocessed() throws Exception {
        String payload = eventPayload("evt_repeat_1", "payment_intent.succeeded", order.getId());

        sendSigned(payload).andExpect(status().isOk());
        sendSigned(payload).andExpect(status().isOk());

        assertThat(orderStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(processedEventRepository.count()).isEqualTo(1);
        // The order was touched only by the first delivery.
        verify(orderService, times(1)).applyPaymentStatus(anyLong(), any());
    }

    @Test
    void lateFailedEvent_doesNotDowngradePaidOrder() throws Exception {
        sendSigned(eventPayload("evt_ok_1", "payment_intent.succeeded", order.getId()))
                .andExpect(status().isOk());
        sendSigned(eventPayload("evt_fail_1", "payment_intent.payment_failed", order.getId()))
                .andExpect(status().isOk());

        assertThat(orderStatus()).isEqualTo(OrderStatus.PAID);
        // Both distinct events are recorded, so a redelivery of the late one is also a no-op.
        assertThat(processedEventRepository.count()).isEqualTo(2);
    }

    @Test
    void failedThenSucceeded_endsPaid() throws Exception {
        sendSigned(eventPayload("evt_fail_2", "payment_intent.payment_failed", order.getId()))
                .andExpect(status().isOk());
        assertThat(orderStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);

        sendSigned(eventPayload("evt_ok_2", "payment_intent.succeeded", order.getId()))
                .andExpect(status().isOk());
        assertThat(orderStatus()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void succeededOnCanceledOrder_staysCanceled_andWarnsAboutManualRefund(CapturedOutput output) throws Exception {
        cancelOrder();

        sendSigned(eventPayload("evt_ok_canceled", "payment_intent.succeeded", order.getId()))
                .andExpect(status().isOk());

        assertThat(orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(processedEventRepository.count()).isEqualTo(1);
        assertThat(output.getOut())
                .contains("Order " + order.getId() + " is CANCELED but its payment succeeded")
                .contains("manual refund");
    }

    @Test
    void failedOnCanceledOrder_doesNotReopenIt(CapturedOutput output) throws Exception {
        cancelOrder();

        sendSigned(eventPayload("evt_fail_canceled", "payment_intent.payment_failed", order.getId()))
                .andExpect(status().isOk());

        assertThat(orderStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(processedEventRepository.count()).isEqualTo(1);
        // No money was captured, so no refund warning for a failed payment.
        assertThat(output.getOut()).doesNotContain("manual refund");
    }

    @Test
    void invalidSignature_returns400_andChangesNothing() throws Exception {
        String payload = eventPayload("evt_forged_1", "payment_intent.succeeded", order.getId());

        mockMvc.perform(post("/api/payment/webhook")
                        .header("Stripe-Signature", sign(payload, "whsec_wrong_secret"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest());

        assertThat(orderStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(processedEventRepository.count()).isZero();
    }

    @Test
    void eventIdColumn_hasUniqueConstraint() {
        processedEventRepository.saveAndFlush(new ProcessedStripeEvent("evt_unique_1", "payment_intent.succeeded"));

        assertThatThrownBy(() -> processedEventRepository.saveAndFlush(
                new ProcessedStripeEvent("evt_unique_1", "payment_intent.succeeded")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // --- helpers -----------------------------------------------------------

    private void cancelOrder() {
        Order canceled = orderRepository.findById(order.getId()).orElseThrow();
        canceled.setStatus(OrderStatus.CANCELED);
        orderRepository.save(canceled);
    }

    private OrderStatus orderStatus() {
        return orderRepository.findById(order.getId()).orElseThrow().getStatus();
    }

    private ResultActions sendSigned(String payload) throws Exception {
        return mockMvc.perform(post("/api/payment/webhook")
                .header("Stripe-Signature", sign(payload, webhookSecret))
                .contentType(MediaType.APPLICATION_JSON)
                .content(payload));
    }

    /** Builds a {@code Stripe-Signature} header: {@code t=<ts>,v1=HMAC_SHA256(secret, "<ts>.<payload>")}. */
    private static String sign(String payload, String secret) throws Exception {
        long timestamp = System.currentTimeMillis() / 1000;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal((timestamp + "." + payload).getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(digest);
    }

    /**
     * Minimal Stripe event JSON.  {@code api_version} must match the SDK's so
     * that {@code EventDataObjectDeserializer#getObject()} deserializes it.
     */
    private static String eventPayload(String eventId, String type, Long orderId) {
        return """
                {
                  "id": "%s",
                  "object": "event",
                  "api_version": "%s",
                  "created": 1700000000,
                  "type": "%s",
                  "data": {
                    "object": {
                      "id": "pi_test_%s",
                      "object": "payment_intent",
                      "metadata": { "orderId": "%d" }
                    }
                  }
                }
                """.formatted(eventId, Stripe.API_VERSION, type, eventId, orderId);
    }
}
