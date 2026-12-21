package com.orderflowapi.service;

import com.orderflowapi.entity.OrderStatus;
import com.orderflowapi.entity.ProcessedStripeEvent;
import com.orderflowapi.repository.ProcessedStripeEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies a verified Stripe payment event to an order exactly once.
 *
 * <p>Within a single transaction it (1) inserts the event id into
 * {@code processed_stripe_events} (unique constraint) and (2) applies the
 * payment status to the order.  If the event was already recorded the call is
 * a no-op.  If a concurrent delivery of the same event commits first, the
 * insert fails with a {@code DataIntegrityViolationException}, the whole
 * transaction (status change included) is rolled back, and the caller treats
 * it as a duplicate.</p>
 */
@Service
public class StripeWebhookService {

    private static final Logger log = LoggerFactory.getLogger(StripeWebhookService.class);

    public enum Result {
        /** Status applied to the order. */
        APPLIED,
        /** Event recorded, but the order was already paid so its status was kept. */
        IGNORED_ALREADY_PAID,
        /** Event recorded, but the order was canceled so it stays CANCELED. */
        IGNORED_CANCELED,
        /** Event id seen before; nothing done. */
        DUPLICATE
    }

    private final ProcessedStripeEventRepository processedEventRepository;
    private final OrderService orderService;

    public StripeWebhookService(ProcessedStripeEventRepository processedEventRepository,
                                OrderService orderService) {
        this.processedEventRepository = processedEventRepository;
        this.orderService = orderService;
    }

    /**
     * @param eventId   Stripe event id ({@code evt_...})
     * @param eventType Stripe event type
     * @param orderId   order referenced by the PaymentIntent metadata
     * @param status    PAID or PAYMENT_FAILED
     */
    @Transactional
    public Result process(String eventId, String eventType, Long orderId, OrderStatus status) {
        if (processedEventRepository.existsByEventId(eventId)) {
            log.info("Stripe event {} already processed; skipping", eventId);
            return Result.DUPLICATE;
        }
        // Flush now so a concurrent duplicate fails here, before the order is touched.
        processedEventRepository.saveAndFlush(new ProcessedStripeEvent(eventId, eventType));
        return switch (orderService.applyPaymentStatus(orderId, status)) {
            case APPLIED -> Result.APPLIED;
            case IGNORED_ALREADY_PAID -> Result.IGNORED_ALREADY_PAID;
            case IGNORED_CANCELED -> Result.IGNORED_CANCELED;
        };
    }
}
