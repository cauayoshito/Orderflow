package com.orderflowapi.entity;

import jakarta.persistence.*;

import java.time.Instant;

/**
 * Record of a Stripe webhook event that has already been processed.
 *
 * <p>The unique constraint on {@code event_id} is what makes the webhook
 * idempotent: the row is inserted in the same transaction as the order status
 * change, so either both are committed or neither is.  A redelivered event
 * (same Stripe {@code evt_...} id) finds the row and is acknowledged without
 * being reprocessed; two concurrent deliveries of the same event cannot both
 * commit because the second insert violates the constraint.</p>
 */
@Entity
@Table(name = "processed_stripe_events",
        uniqueConstraints = @UniqueConstraint(name = "uk_processed_stripe_events_event_id",
                columnNames = "event_id"))
public class ProcessedStripeEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, length = 255)
    private String eventId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "processed_at", nullable = false)
    private Instant processedAt = Instant.now();

    protected ProcessedStripeEvent() {
    }

    public ProcessedStripeEvent(String eventId, String eventType) {
        this.eventId = eventId;
        this.eventType = eventType;
    }

    public Long getId() {
        return id;
    }

    public String getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }
}
