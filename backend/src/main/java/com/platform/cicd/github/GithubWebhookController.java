package com.platform.cicd.github;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/webhooks")
@RequiredArgsConstructor
@Slf4j
public class GithubWebhookController {

    private final GithubWebhookService webhookService;
    private final GithubWebhookSignatureService signatureService;

    @PostMapping("/github")
    public ResponseEntity<?> handleGithubWebhook(
            @RequestHeader(value = "X-GitHub-Event", required = false) String eventType,
            @RequestHeader(value = "X-GitHub-Delivery", required = false) String deliveryId,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signatureHeader,
            @RequestBody(required = false) byte[] rawPayload
    ) {
        // Enforce signature verification on raw bytes before JSON parsing or reserving delivery IDs
        if (signatureHeader == null || signatureHeader.isBlank() || rawPayload == null || !signatureService.verifySignature(rawPayload, signatureHeader)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("error", "Unauthorized", "message", "Invalid webhook signature"));
        }

        if (deliveryId == null || deliveryId.isBlank() || eventType == null || eventType.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Bad Request", "message", "Missing required webhook headers"));
        }

        GithubWebhookResponse response = webhookService.processWebhook(deliveryId, eventType, rawPayload);
        if ("RETRY_PENDING".equals(response.getStatus())) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(response);
        }
        if ("IN_FLIGHT".equals(response.getStatus())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(response);
        }
        return ResponseEntity.ok(response);
    }
}

