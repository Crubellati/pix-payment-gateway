package com.crubellati.pixgateway.domain;

public class RefundExceedsRemainingException extends RuntimeException {

    private final long remainingRefundableCents;
    private final long requestedAmountCents;

    public RefundExceedsRemainingException(long remainingRefundableCents, long requestedAmountCents) {
        super("Refund amount %d exceeds remaining refundable amount %d".formatted(requestedAmountCents, remainingRefundableCents));
        this.remainingRefundableCents = remainingRefundableCents;
        this.requestedAmountCents = requestedAmountCents;
    }

    public long getRemainingRefundableCents() { return remainingRefundableCents; }
    public long getRequestedAmountCents() { return requestedAmountCents; }
}
