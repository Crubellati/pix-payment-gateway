package com.crubellati.pixgateway.messaging;

import com.crubellati.pixgateway.service.PspWebhookProcessor;
import com.crubellati.pixgateway.service.WebhookDeliveryService;
import com.crubellati.pixgateway.service.WebhookFanoutService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class PixQueueHandlersTest {

    private PspWebhookProcessor pspWebhookProcessor;
    private WebhookFanoutService webhookFanoutService;
    private WebhookDeliveryService webhookDeliveryService;
    private PixQueueHandlers handlers;

    @BeforeEach
    void setUp() {
        pspWebhookProcessor = mock(PspWebhookProcessor.class);
        webhookFanoutService = mock(WebhookFanoutService.class);
        webhookDeliveryService = mock(WebhookDeliveryService.class);
        handlers = new PixQueueHandlers(pspWebhookProcessor, webhookFanoutService, webhookDeliveryService);
    }

    @Test
    void delegatesMessagesToTheServices() {
        UUID fanoutId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        handlers.handlePspWebhook("{\"eventId\":\"evt-1\"}");
        handlers.handleWebhookFanout(fanoutId.toString());
        handlers.handleWebhookDelivery(deliveryId.toString());

        verify(pspWebhookProcessor).process("{\"eventId\":\"evt-1\"}");
        verify(webhookFanoutService).fanout(fanoutId);
        verify(webhookDeliveryService).attemptDelivery(deliveryId);
    }

    @Test
    void propagatesProcessorFanoutAndDeliveryExceptionsSoTheBrokerCanRetry() {
        doThrow(new IllegalStateException("db down")).when(pspWebhookProcessor).process(any());
        doThrow(new IllegalStateException("fanout failed")).when(webhookFanoutService).fanout(any());
        doThrow(new IllegalStateException("delivery failed")).when(webhookDeliveryService).attemptDelivery(any());

        UUID id = UUID.randomUUID();
        assertThatThrownBy(() -> handlers.handlePspWebhook("{}")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> handlers.handleWebhookFanout(id.toString())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> handlers.handleWebhookDelivery(id.toString())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsInvalidIdentifiersSoTheMessageIsDeadLettered() {
        assertThatThrownBy(() -> handlers.handleWebhookFanout("not-a-uuid")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> handlers.handleWebhookDelivery("not-a-uuid")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deadLetterHandlerOnlyLogsAndNeverThrows() {
        assertThatCode(() -> handlers.handleDeadLetter("{\"deliveryId\":\"123\"}")).doesNotThrowAnyException();
    }
}
