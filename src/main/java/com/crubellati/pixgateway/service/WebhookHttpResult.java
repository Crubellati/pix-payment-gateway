package com.crubellati.pixgateway.service;

public record WebhookHttpResult(int statusCode, String errorMessage) {

    public boolean success() {
        return statusCode >= 200 && statusCode < 300;
    }
}
