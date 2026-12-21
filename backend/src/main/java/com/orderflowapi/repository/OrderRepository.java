package com.orderflowapi.repository;

import com.orderflowapi.entity.Order;
import com.orderflowapi.entity.Customer;
import com.orderflowapi.entity.OrderStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Repository for Order entities.  Provides finders for a customer's orders,
 * recent orders and date-bounded queries used by the dashboard and AI
 * summaries.
 */
public interface OrderRepository extends JpaRepository<Order, Long> {

    List<Order> findByCustomer(Customer customer);

    /** Most recent orders first, capped by the {@code Pageable}/top-N keyword. */
    List<Order> findTop10ByOrderByOrderDateDesc();

    /** Orders placed on or after the given timestamp (e.g. weekly summary). */
    List<Order> findByOrderDateAfter(LocalDateTime since);

    long countByStatus(OrderStatus status);

    /** An order only if it belongs to the given customer (ownership check). */
    Optional<Order> findByIdAndCustomerId(Long id, Long customerId);

    boolean existsByIdAndCustomerId(Long id, Long customerId);

    /** Loads an order with a row lock (SELECT ... FOR UPDATE) for payment webhook updates. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") Long id);
}
