package com.platform.cicd.github;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class WebhookDeliveryService {

    public static final Duration DEFAULT_LEASE_DURATION = Duration.ofMinutes(5);

    private final WebhookDeliveryRepository webhookDeliveryRepository;
    private final RepositoryRepository repositoryRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookDelivery registerDelivery(Long repositoryId,
                                            String deliveryId,
                                            String eventType,
                                            String senderUsername,
                                            boolean signatureVerified,
                                            WebhookProcessingStatus initialStatus) {
        if (deliveryId == null || deliveryId.isBlank()) {
            throw new IllegalArgumentException("Webhook delivery ID is required");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("Webhook event type is required");
        }
        if (senderUsername == null || senderUsername.isBlank()) {
            throw new IllegalArgumentException("Sender username is required");
        }

        if (initialStatus == WebhookProcessingStatus.RETRY_PENDING) {
            throw new IllegalArgumentException("Deliveries cannot be registered directly in RETRY_PENDING status; scheduled backoff is required");
        }

        // Enforce deduplication based on unique delivery ID
        if (webhookDeliveryRepository.existsByDeliveryId(deliveryId.trim())) {
            throw new ResourceConflictException("Duplicate webhook delivery ID received: " + deliveryId);
        }

        Repository repository = repositoryRepository.findById(repositoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        Instant now = Instant.now();
        WebhookProcessingStatus status = initialStatus != null ? initialStatus
                : (signatureVerified ? WebhookProcessingStatus.PROCESSING : WebhookProcessingStatus.FAILED);

        if (status == WebhookProcessingStatus.RETRY_PENDING) {
            throw new IllegalArgumentException("Deliveries cannot be registered directly in RETRY_PENDING without scheduled backoff");
        }

        // Assign a processing lease ONLY when genuinely entering PROCESSING.
        // Deliveries that are merely RECEIVED or waiting MUST NOT be assigned a processing lease.
        Instant leaseStart = (status == WebhookProcessingStatus.PROCESSING) ? now : null;

        WebhookDelivery delivery = WebhookDelivery.builder()
                .repository(repository)
                .deliveryId(deliveryId.trim())
                .eventType(eventType.trim())
                .senderUsername(senderUsername.trim())
                .signatureVerified(signatureVerified)
                .processingStatus(status)
                .attemptCount(status == WebhookProcessingStatus.PROCESSING ? 1 : (status == WebhookProcessingStatus.RECEIVED ? 0 : 1))
                .maxAttempts(3)
                .processingStartedAt(leaseStart)
                .lastAttemptedAt(status == WebhookProcessingStatus.PROCESSING ? now : null)
                .nextRetryAt(null)
                .errorMessage(signatureVerified ? null : "Invalid HMAC signature header")
                .build();

        return webhookDeliveryRepository.save(delivery);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookDelivery registerDelivery(Long repositoryId,
                                            String deliveryId,
                                            String eventType,
                                            String senderUsername,
                                            boolean signatureVerified) {
        return registerDelivery(repositoryId, deliveryId, eventType, senderUsername, signatureVerified,
                signatureVerified ? WebhookProcessingStatus.PROCESSING : WebhookProcessingStatus.FAILED);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookDelivery updateProcessingStatus(Long deliveryId, WebhookProcessingStatus status, String errorMessage) {
        if (status == WebhookProcessingStatus.RETRY_PENDING) {
            throw new IllegalArgumentException("Use markForRetry(...) to transition to RETRY_PENDING with an explicit, non-null nextRetryAt timestamp");
        }

        WebhookDelivery delivery = webhookDeliveryRepository.findById(deliveryId)
                .orElseThrow(() -> new ResourceNotFoundException("Webhook delivery not found with id: " + deliveryId));

        delivery.setProcessingStatus(status);
        if (status != WebhookProcessingStatus.PROCESSING) {
            delivery.setProcessingStartedAt(null);
        } else if (delivery.getProcessingStartedAt() == null) {
            delivery.setProcessingStartedAt(Instant.now());
        }
        // Exiting RETRY_PENDING or entering terminal/processing states clears scheduled retry metadata
        delivery.setNextRetryAt(null);

        if (errorMessage != null && !errorMessage.isBlank()) {
            delivery.setErrorMessage(errorMessage.trim());
        }

        return webhookDeliveryRepository.save(delivery);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookDelivery markForRetry(Long deliveryId, Instant nextRetryAt, String errorMessage) {
        if (nextRetryAt == null) {
            throw new IllegalArgumentException("nextRetryAt must not be null when transitioning to RETRY_PENDING");
        }

        WebhookDelivery delivery = webhookDeliveryRepository.findById(deliveryId)
                .orElseThrow(() -> new ResourceNotFoundException("Webhook delivery not found with id: " + deliveryId));

        delivery.setProcessingStatus(WebhookProcessingStatus.RETRY_PENDING);
        delivery.setNextRetryAt(nextRetryAt);
        delivery.setLastAttemptedAt(Instant.now());
        delivery.setProcessingStartedAt(null);
        if (errorMessage != null && !errorMessage.isBlank()) {
            delivery.setErrorMessage(errorMessage.trim());
        }

        return webhookDeliveryRepository.save(delivery);
    }

    /**
     * Recovers an inconsistent RETRY_PENDING delivery that has a NULL next_retry_at timestamp.
     * Prevents immediate eligibility by either moving to terminal FAILED or assigning an explicit future backoff.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookDelivery recoverInconsistentRetryDelivery(Long deliveryId, boolean moveToTerminalFailed) {
        WebhookDelivery delivery = webhookDeliveryRepository.findById(deliveryId)
                .orElseThrow(() -> new ResourceNotFoundException("Webhook delivery not found with id: " + deliveryId));

        if (delivery.getProcessingStatus() != WebhookProcessingStatus.RETRY_PENDING || delivery.getNextRetryAt() != null) {
            return delivery;
        }

        int currentAttempts = delivery.getAttemptCount() != null ? delivery.getAttemptCount() : 1;
        int maxAttempts = delivery.getMaxAttempts() != null ? delivery.getMaxAttempts() : 3;

        if (moveToTerminalFailed || currentAttempts >= maxAttempts) {
            String diagnostic = "Inconsistent retry record recovered to terminal state: missing next_retry_at (attempts "
                    + currentAttempts + "/" + maxAttempts + ")";
            log.warn("Webhook delivery {}: {}", delivery.getDeliveryId(), diagnostic);
            delivery.setProcessingStatus(WebhookProcessingStatus.FAILED);
            delivery.setErrorMessage(diagnostic);
            delivery.setProcessingStartedAt(null);
            delivery.setNextRetryAt(null);
            return webhookDeliveryRepository.save(delivery);
        } else {
            Instant explicitNextRetry = Instant.now().plus(Duration.ofMinutes(1));
            String diagnostic = "Inconsistent retry record recovered to scheduled state: assigned explicit backoff until " + explicitNextRetry;
            log.warn("Webhook delivery {}: {}", delivery.getDeliveryId(), diagnostic);
            delivery.setNextRetryAt(explicitNextRetry);
            delivery.setErrorMessage(diagnostic);
            delivery.setProcessingStartedAt(null);
            return webhookDeliveryRepository.save(delivery);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WebhookDelivery recoverInconsistentRetryDelivery(Long deliveryId) {
        return recoverInconsistentRetryDelivery(deliveryId, true);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<WebhookDelivery> reconcileInconsistentRetryDeliveries(boolean moveToTerminalFailed) {
        List<WebhookDelivery> inconsistent = webhookDeliveryRepository.findInconsistentRetryDeliveries(WebhookProcessingStatus.RETRY_PENDING);
        List<WebhookDelivery> recovered = new java.util.ArrayList<>();
        for (WebhookDelivery d : inconsistent) {
            recovered.add(recoverInconsistentRetryDelivery(d.getId(), moveToTerminalFailed));
        }
        return recovered;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claimDeliveryForRetry(Long deliveryId, WebhookProcessingStatus expectedStatus, Instant now) {
        if (expectedStatus != WebhookProcessingStatus.RETRY_PENDING) {
            throw new IllegalArgumentException("Retry claim only permits expectedStatus RETRY_PENDING, cannot claim from: " + expectedStatus);
        }
        int updated = webhookDeliveryRepository.claimDeliveryForRetry(
                deliveryId,
                WebhookProcessingStatus.RETRY_PENDING,
                WebhookProcessingStatus.PROCESSING,
                now != null ? now : Instant.now()
        );
        return updated > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claimDeliveryForRetry(Long deliveryId, Instant now) {
        return claimDeliveryForRetry(deliveryId, WebhookProcessingStatus.RETRY_PENDING, now);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean claimDeliveryForRetry(Long deliveryId) {
        return claimDeliveryForRetry(deliveryId, WebhookProcessingStatus.RETRY_PENDING, Instant.now());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recoverExpiredProcessingLease(Long deliveryId, Duration leaseDuration) {
        Instant now = Instant.now();
        Instant cutoff = now.minus(leaseDuration != null ? leaseDuration : DEFAULT_LEASE_DURATION);
        int updated = webhookDeliveryRepository.recoverExpiredProcessingLease(
                deliveryId,
                WebhookProcessingStatus.PROCESSING,
                WebhookProcessingStatus.PROCESSING,
                cutoff,
                now
        );
        return updated > 0;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recoverExpiredProcessingLease(Long deliveryId) {
        return recoverExpiredProcessingLease(deliveryId, DEFAULT_LEASE_DURATION);
    }

    public boolean isLeaseExpired(WebhookDelivery delivery, Duration leaseDuration) {
        if (delivery == null || delivery.getProcessingStatus() != WebhookProcessingStatus.PROCESSING) {
            return false;
        }
        if (delivery.getProcessingStartedAt() == null) {
            return true;
        }
        Duration duration = leaseDuration != null ? leaseDuration : DEFAULT_LEASE_DURATION;
        return delivery.getProcessingStartedAt().isBefore(Instant.now().minus(duration));
    }

    public boolean isLeaseExpired(WebhookDelivery delivery) {
        return isLeaseExpired(delivery, DEFAULT_LEASE_DURATION);
    }

    @Transactional(readOnly = true)
    public WebhookDelivery getDelivery(String deliveryId) {
        return webhookDeliveryRepository.findByDeliveryId(deliveryId.trim())
                .orElseThrow(() -> new ResourceNotFoundException("Webhook delivery not found for delivery ID: " + deliveryId));
    }

    @Transactional(readOnly = true)
    public List<WebhookDelivery> getDeliveriesByRepository(Long trustedUserId, Long repositoryId) {
        // Enforce tenant ownership of the repository before exposing its deliveries
        if (!repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId).isPresent()) {
            throw new ResourceNotFoundException("Repository not found with id: " + repositoryId);
        }
        return webhookDeliveryRepository.findByRepositoryIdAndRepositoryUserIdOrderByCreatedAtDesc(repositoryId, trustedUserId);
    }

    @Transactional(readOnly = true)
    public List<WebhookDelivery> getDeliveriesOlderThan(Instant cutoff) {
        return webhookDeliveryRepository.findByCreatedAtBefore(cutoff);
    }
}

