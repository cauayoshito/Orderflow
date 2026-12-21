package com.orderflowapi.service;

import com.orderflowapi.entity.Customer;
import com.orderflowapi.entity.Order;
import com.orderflowapi.entity.OrderStatus;
import com.orderflowapi.repository.CustomerRepository;
import com.orderflowapi.repository.OrderRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * The WebSocket status notification must only go out once the order change
 * is committed: never before, and never for a rolled-back change.
 */
@SpringBootTest
@ActiveProfiles("test")
class OrderStatusPublishAfterCommitTest {

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @SpyBean
    private SimpMessagingTemplate messagingTemplate;

    private Customer customer;
    private Order order;

    @BeforeEach
    void setUp() {
        customer = new Customer();
        customer.setName("Publish User");
        customer.setEmail("publish-" + UUID.randomUUID() + "@example.com");
        customer = customerRepository.save(customer);
        order = orderRepository.save(new Order(customer));
        clearInvocations(messagingTemplate);
    }

    @AfterEach
    void tearDown() {
        orderRepository.deleteById(order.getId());
        customerRepository.deleteById(customer.getId());
    }

    @Test
    void notificationIsSentOnlyAfterCommit() {
        transactionTemplate.executeWithoutResult(tx -> {
            orderService.updateOrderStatus(order.getId(), OrderStatus.CONFIRMED);
            // Still inside the transaction: nothing published yet.
            verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
        });

        verify(messagingTemplate, times(1))
                .convertAndSend(eq("/topic/orders/" + order.getId()), any(Object.class));
    }

    @Test
    void noNotificationWhenTransactionRollsBack() {
        transactionTemplate.executeWithoutResult(tx -> {
            orderService.applyPaymentStatus(order.getId(), OrderStatus.PAID);
            tx.setRollbackOnly();
        });

        verify(messagingTemplate, never()).convertAndSend(anyString(), any(Object.class));
        assertThat(orderRepository.findById(order.getId()).orElseThrow().getStatus())
                .isEqualTo(OrderStatus.PENDING);
    }
}
