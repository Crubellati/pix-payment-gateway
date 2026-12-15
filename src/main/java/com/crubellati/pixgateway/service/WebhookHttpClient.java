package com.crubellati.pixgateway.service;

import java.util.Map;

public interface WebhookHttpClient {

    WebhookHttpResult post(String url, Map<String, String> headers, String body);
}
