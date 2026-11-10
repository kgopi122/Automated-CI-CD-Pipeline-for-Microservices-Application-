package com.platform.cicd.github;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
@RequiredArgsConstructor
public class WebhookPayloadService {

    private final WebhookPayloadRepository webhookPayloadRepository;
    private final WebhookDeliveryRepository webhookDeliveryRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookPayload savePayload(Long webhookDeliveryId, String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            throw new IllegalArgumentException("Payload JSON cannot be empty");
        }

        WebhookDelivery delivery = webhookDeliveryRepository.findById(webhookDeliveryId)
                .orElseThrow(() -> new ResourceNotFoundException("Webhook delivery not found with id: " + webhookDeliveryId));

        if (webhookPayloadRepository.findByWebhookDeliveryId(webhookDeliveryId).isPresent()) {
            throw new ResourceConflictException("Payload already stored for webhook delivery id: " + webhookDeliveryId);
        }

        WebhookPayload payload = WebhookPayload.builder()
                .webhookDelivery(delivery)
                .payloadJson(payloadJson.trim())
                .build();

        return webhookPayloadRepository.save(payload);
    }

    @Transactional(readOnly = true)
    public WebhookPayload getPayloadByDeliveryId(Long webhookDeliveryId) {
        return webhookPayloadRepository.findByWebhookDeliveryId(webhookDeliveryId)
                .orElseThrow(() -> new ResourceNotFoundException("Payload not found for webhook delivery id: " + webhookDeliveryId));
    }

    @Transactional
    public void prunePayloadsOlderThan(Instant cutoff) {
        // Prunes raw JSON payloads older than cutoff without touching webhook_deliveries metadata
        webhookPayloadRepository.deleteByCreatedAtBefore(cutoff);
    }
}

