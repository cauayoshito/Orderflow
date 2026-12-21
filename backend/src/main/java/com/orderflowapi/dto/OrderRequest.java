package com.orderflowapi.dto;

import jakarta.validation.constraints.NotEmpty;
import java.util.List;

/**
 * Request DTO used when placing a new order: the products and quantities being
 * purchased.  At least one item is required.
 *
 * <p>There is deliberately no customer id here: the order always belongs to
 * the authenticated user (see {@code CurrentUser}).  A {@code customerId} sent
 * in the JSON body is ignored.</p>
 */
public class OrderRequest {

    @NotEmpty
    private List<OrderItemRequest> items;

    public OrderRequest() {
    }

    public OrderRequest(List<OrderItemRequest> items) {
        this.items = items;
    }

    public List<OrderItemRequest> getItems() {
        return items;
    }

    public void setItems(List<OrderItemRequest> items) {
        this.items = items;
    }
}
