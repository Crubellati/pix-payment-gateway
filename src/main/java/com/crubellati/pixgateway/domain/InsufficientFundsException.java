package com.crubellati.pixgateway.domain;

public class InsufficientFundsException extends RuntimeException {

    private final long availableBalanceCents;
    private final long requestedAmountCents;

    public InsufficientFundsException(long availableBalanceCents, long requestedAmountCents) {
        super("Insufficient funds: available=%d cents, requested=%d cents".formatted(availableBalanceCents, requestedAmountCents));
        this.availableBalanceCents = availableBalanceCents;
        this.requestedAmountCents = requestedAmountCents;
    }

    public long getAvailableBalanceCents() { return availableBalanceCents; }
    public long getRequestedAmountCents() { return requestedAmountCents; }
}
