package com.orderflowapi.repository;

import com.orderflowapi.entity.ProcessedStripeEvent;
import org.springframework.data.jpa.repository.JpaRepository;

/** Stripe events already handled by the payment webhook (idempotency log). */
public interface ProcessedStripeEventRepository extends JpaRepository<ProcessedStripeEvent, Long> {

    boolean existsByEventId(String eventId);
}
