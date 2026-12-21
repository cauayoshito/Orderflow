package com.orderflowapi.controller;

import com.orderflowapi.dto.*;
import com.orderflowapi.entity.OrderStatus;
import com.orderflowapi.security.CurrentUser;
import com.orderflowapi.service.OrderService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * REST controller exposing operations for managing orders.  Separate endpoints
 * are provided for customers (to create and view their own orders) and
 * administrators (to view and update the status of any order).  Access to
 * these endpoints is restricted by path patterns configured in
 * {@link com.orderflowapi.security.SecurityConfig}.
 *
 * <p>Customer endpoints are scoped to the authenticated user's customer
 * profile ({@link CurrentUser}); ids sent by the client never decide whose
 * data is read or written.  ADMIN can read any order.</p>
 */
@RestController
@RequestMapping("/api")
public class OrderController {

    private final OrderService orderService;
    private final CurrentUser currentUser;

    public OrderController(OrderService orderService, CurrentUser currentUser) {
        this.orderService = orderService;
        this.currentUser = currentUser;
    }

    /**
     * Place a new order for the authenticated user's customer profile.
     *
     * @param request items to order (any customer id in the body is ignored)
     * @return the created order
     */
    @PostMapping("/customer/orders")
    public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody OrderRequest request,
                                                     Authentication authentication) {
        Long customerId = currentUser.requireCustomerId(authentication);
        OrderResponse created = orderService.createOrder(customerId, request);
        return new ResponseEntity<>(created, HttpStatus.CREATED);
    }

    /**
     * Retrieve a single order by id.  A customer only sees their own orders
     * (404 otherwise); ADMIN sees any order.
     *
     * @param id order identifier
     * @return the order
     */
    @GetMapping("/customer/orders/{id}")
    public ResponseEntity<OrderResponse> getOrderById(@PathVariable Long id, Authentication authentication) {
        OrderResponse order = currentUser.isAdmin(authentication)
                ? orderService.getOrderById(id)
                : orderService.getOrderForCustomer(id, currentUser.requireCustomerId(authentication));
        return ResponseEntity.ok(order);
    }

    /**
     * Retrieve all orders for a given customer.  ADMIN can pass any customer
     * id; a customer may only pass their own (403 otherwise).
     *
     * @param customerId the customer identifier
     * @return list of orders for the customer
     */
    @GetMapping("/customer/orders/customer/{customerId}")
    public ResponseEntity<List<OrderResponse>> getOrdersByCustomer(@PathVariable Long customerId,
                                                                   Authentication authentication) {
        if (!currentUser.isAdmin(authentication)
                && !customerId.equals(currentUser.requireCustomerId(authentication))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot list another customer's orders");
        }
        List<OrderResponse> orders = orderService.getOrdersByCustomerId(customerId);
        return ResponseEntity.ok(orders);
    }

    /**
     * List all orders in the system.  Accessible only to ADMIN role.
     *
     * @return list of all orders
     */
    @GetMapping("/admin/orders")
    public ResponseEntity<List<OrderResponse>> getAllOrders() {
        List<OrderResponse> orders = orderService.getAllOrders();
        return ResponseEntity.ok(orders);
    }

    /**
     * Update the status of an order.  Accessible only to ADMIN role.  The
     * request body must contain a valid status string that maps to the
     * {@link OrderStatus} enum.  Invalid transitions will result in an
     * IllegalStateException.
     *
     * @param id      the order id
     * @param request the desired new status
     * @return the updated order
     */
    @PatchMapping("/admin/orders/{id}/status")
    public ResponseEntity<OrderResponse> updateOrderStatus(@PathVariable Long id,
                                                           @Valid @RequestBody OrderStatusUpdateRequest request) {
        OrderStatus status;
        try {
            status = OrderStatus.valueOf(request.getStatus().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid order status: " + request.getStatus());
        }
        OrderResponse updated = orderService.updateOrderStatus(id, status);
        return ResponseEntity.ok(updated);
    }
}
